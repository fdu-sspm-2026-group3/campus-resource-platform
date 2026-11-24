package com.fudan.csp.m2room.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;

/** G2-15-T1b：时长、配置失败、流程及请求幂等；复用独立 HTTP 夹具。 */
class RoomBookingSubmissionBoundaryTest extends RoomBookingSubmissionFixture {
    @ParameterizedTest
    @CsvSource({"60,120", "60,45", "60,0", "60,-60", "90,120"})
    void req_m2_002_invalidDurationDoesNotPersist(String limit, int minutes) throws Exception {
        configValue = limit;
        assertRejected(submit("duration", minutes, APPLICANT), 400, "INVALID_ARGUMENT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"59", "2147483648", "60.5", "\"60\"", "null", "true", "{}", "[]"})
    void req_m2_002_invalidConfigDoesNotPersist(String value) throws Exception {
        configValue = value;
        assertRejected(submit("invalid-config", 60, APPLICANT), 503, "UPSTREAM_UNAVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 401, 403, 500, 503})
    void req_m2_002_unreadableConfigDoesNotPersist(int status) throws Exception {
        configStatus = status;
        assertRejected(submit("config-failure", 60, APPLICANT), 503, "UPSTREAM_UNAVAILABLE");
    }

    @Test
    void req_m2_002_configTimeoutDoesNotPersist() throws Exception {
        configGate = new CountDownLatch(1);
        try {
            assertRejected(submit("config-timeout", 60, APPLICANT), 503, "UPSTREAM_UNAVAILABLE");
            assertThat(CALLS.stream().filter(call -> call.path().contains("/configs/")).count()).isBetween(1L, 3L);
        } finally {
            configGate.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"60", "90", "120", "2147483647"})
    void req_m2_002_validConfigRangeIsSaved(String limit) throws Exception {
        configValue = limit;
        var response = submit("valid-limit", 60, APPLICANT);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(businessRows()).containsExactly(1L, 1L, 1L, 1L);
        assertThat(jdbc.queryForList("SELECT duration_config_key, duration_config_version, "
                        + "max_booking_minutes_at_submit FROM room_booking"))
                .extracting("duration_config_key", "duration_config_version", "max_booking_minutes_at_submit")
                .containsExactly(tuple(CONFIG_KEY, 3L, Integer.parseInt(limit)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void req_m2_003_missingFlowOrApproverDoesNotPersist(boolean missingFlow) throws Exception {
        if (missingFlow) {
            jdbc.update("UPDATE approval_flow_version SET is_active = FALSE WHERE id = ?", flowId);
        } else {
            jdbc.update("UPDATE approval_flow_node SET deleted_at = CURRENT_TIMESTAMP WHERE flow_version_id = ?", flowId);
        }
        assertRejected(submit("missing-flow", 60, APPLICANT), 409, "APPROVAL_CHAIN_NOT_CONFIGURED");
    }

    @Test
    void req_m2_002_configChangeAffectsNewBookingButPreservesExistingSnapshot() throws Exception {
        var first = submit("first", 60, APPLICANT);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        configValue = "120";
        configVersion = 4;
        jdbc.update("UPDATE approval_flow_version SET is_active = FALSE WHERE id = ?", flowId);
        long nextFlow = jdbc.queryForObject("INSERT INTO approval_flow_version(room_id, version_no, is_active) "
                + "VALUES (?, 2, TRUE) RETURNING id", Long.class, ROOM);
        jdbc.update("INSERT INTO approval_flow_node(flow_version_id, level, approver_user_id) VALUES (?, 1, ?)",
                nextFlow, APPROVER + 1);
        var second = submit("second", 120, APPLICANT);
        assertThat(second.getStatusCode().value()).isEqualTo(201);
        assertThat(businessRows()).containsExactly(2L, 2L, 2L, 2L);
        assertThat(jdbc.queryForList("SELECT max_booking_minutes_at_submit FROM room_booking ORDER BY id"))
                .extracting("max_booking_minutes_at_submit").containsExactly(60, 120);
        assertThat(jdbc.queryForList("SELECT approver_user_id FROM approval_node ORDER BY booking_id"))
                .extracting("approver_user_id").containsExactly(APPROVER, APPROVER + 1);
        assertThat(jdbc.queryForList("SELECT duration_config_version, approval_flow_version_id FROM room_booking ORDER BY id"))
                .extracting("duration_config_version", "approval_flow_version_id")
                .containsExactly(tuple(3L, flowId), tuple(4L, nextFlow));
    }

    @Test
    void req_m2_002_sameKeyReplaysAfterDependenciesBecomeUnavailable() throws Exception {
        var first = submit("replay", 60, APPLICANT);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        var saved = jdbc.queryForList("SELECT * FROM room_booking");
        CALLS.clear();
        configStatus = 503;
        jdbc.update("UPDATE approval_flow_version SET is_active = FALSE WHERE id = ?", flowId);
        var replay = submit("replay", 60, APPLICANT);
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(JSON.readTree(replay.getBody())).isEqualTo(JSON.readTree(first.getBody()));
        assertThat(businessRows()).containsExactly(1L, 1L, 1L, 1L);
        assertThat(jdbc.queryForList("SELECT * FROM room_booking")).isEqualTo(saved);
        assertThat(CALLS).noneMatch(call -> call.path().contains("/configs/")
                || call.path().equals(ROOM_PATH) || call.path().equals(AVAILABILITY_PATH));
        assertThat(CALLS).anyMatch(call -> call.path().equals(IDENTITY + "/authorize"));
    }

    @Test
    void req_m2_002_sameKeyDifferentBodyReturnsConflict() throws Exception {
        configValue = "120";
        assertThat(submit("conflict", 60, APPLICANT).getStatusCode().value()).isEqualTo(201);
        var before = jdbc.queryForList("SELECT * FROM room_booking");
        var response = submit("conflict", 120, APPLICANT);
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(JSON.readTree(response.getBody()).path("code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(businessRows()).containsExactly(1L, 1L, 1L, 1L);
        assertThat(jdbc.queryForList("SELECT * FROM room_booking")).isEqualTo(before);
    }

    @Test
    void req_m2_002_sameKeyIsIsolatedBetweenApplicants() throws Exception {
        var first = submit("shared", 60, APPLICANT);
        var second = submit("shared", 60, APPLICANT + 1);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getStatusCode().value()).isEqualTo(201);
        assertThat(JSON.readTree(first.getBody()).path("bookingId").asLong())
                .isNotEqualTo(JSON.readTree(second.getBody()).path("bookingId").asLong());
        assertThat(businessRows()).containsExactly(2L, 2L, 2L, 2L);
        assertThat(jdbc.queryForList("SELECT applicant_id FROM booking_submission_receipt ORDER BY applicant_id"))
                .extracting("applicant_id").containsExactly(APPLICANT, APPLICANT + 1);
    }

    @Test
    void req_m2_002_concurrentSameKeyCreatesOneBooking() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<ResponseEntity<String>> request = () -> {
            ready.countDown();
            assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
            return submit("concurrent", 60, APPLICANT);
        };
        try {
            var first = executor.submit(request);
            var second = executor.submit(request);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var responses = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertThat(responses).allSatisfy(response -> assertThat(response.getStatusCode().value()).isEqualTo(201));
            assertThat(JSON.readTree(responses.get(0).getBody())).isEqualTo(JSON.readTree(responses.get(1).getBody()));
            assertThat(businessRows()).containsExactly(1L, 1L, 1L, 1L);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void assertRejected(ResponseEntity<String> response, int status, String code) throws Exception {
        var body = JSON.readTree(response.getBody());
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(response.getStatusCode().value()).isEqualTo(status);
        softly.assertThat(body.path("code").asText()).isEqualTo(code);
        softly.assertThat(body.path("traceId").asText()).isEqualTo(TRACE);
        softly.assertThat(body.path("message").asText()).isNotBlank();
        softly.assertThat(body.path("details").isObject()).isTrue();
        softly.assertThat(businessRows()).as("拒绝后申请、节点、记录、回执均为空").containsExactly(0L, 0L, 0L, 0L);
        softly.assertAll();
    }
}
