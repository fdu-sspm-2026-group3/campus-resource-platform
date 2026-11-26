package com.fudan.csp.m2room.api;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** G2-22-T1 / REQ-M2-006：M1 负责冲突判定，M2 必须在提交阶段消费其结果。 */
class RoomBookingAvailabilityTest extends RoomBookingSubmissionFixture {
    @Test
    void req_m2_006_wholeHourQueryRetainsSecondsForM1InstantBinding() throws Exception {
        var response = submit("m1-rfc3339-hour", 60, APPLICANT);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        var calls = CALLS.stream().filter(call -> call.path().equals(AVAILABILITY_PATH)).toList();
        assertThat(calls).hasSize(1);
        var query = calls.get(0).query();
        // M1 按 Instant 绑定查询参数；OffsetDateTime.parse 会接受省略秒的值，掩盖真实 HTTP 400。
        assertThatCode(() -> Instant.parse(query.get("from"))).doesNotThrowAnyException();
        assertThatCode(() -> Instant.parse(query.get("to"))).doesNotThrowAnyException();
        assertThat(Instant.parse(query.get("from"))).isEqualTo(FROM.toInstant());
        assertThat(Instant.parse(query.get("to"))).isEqualTo(FROM.plusHours(1).toInstant());
        assertThat(businessRows()).containsExactly(1L, 1L, 1L, 1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SEAT_RESERVATION", "ROOM_BLOCK", "UNAVAILABLE_MASTER", "OUT_OF_OPEN_WINDOW"})
    void req_m2_006_m1ConflictRejectsSubmissionWithoutPersisting(String type) throws Exception {
        Map<String, Object> conflict = switch (type) {
            case "SEAT_RESERVATION" -> Map.of("type", type, "count", 1, "sampleSeatNos", List.of("TEST-01"));
            case "ROOM_BLOCK" -> Map.of("type", type, "source", "M3_MAINTENANCE", "sourceRef", "fixture-ticket");
            default -> Map.of("type", type);
        };
        availabilityReply = new AvailabilityReply(200, Map.of("roomId", ROOM, "bookable", false,
                "conflicts", List.of(conflict), "totalSeats", type.equals("UNAVAILABLE_MASTER") ? 0 : 30,
                "occupiedSeats", type.equals("SEAT_RESERVATION") ? 1 : 0), null);
        assertRejected(submit("m1-conflict", 60, APPLICANT), 409, "ROOM_TIME_CONFLICT", 1);
    }

    @ParameterizedTest
    @CsvSource({"401,UNAUTHENTICATED", "403,FORBIDDEN_MISSING_PERMISSION"})
    void req_m2_006_m1ServiceIdentityRefusalIsNotApplicantDenial(int status, String code) throws Exception {
        availabilityReply = errorReply(status, code);
        assertRejected(submit("m1-refused", 60, APPLICANT), 503, "UPSTREAM_UNAVAILABLE", 3);
    }

    @ParameterizedTest
    @CsvSource({"500,INTERNAL_ERROR", "503,UPSTREAM_UNAVAILABLE"})
    void req_m2_006_m1FailureRejectsSubmissionWithBoundedAttempts(int status, String code) throws Exception {
        availabilityReply = errorReply(status, code);
        assertRejected(submit("m1-failure", 60, APPLICANT), 503, "UPSTREAM_UNAVAILABLE", 3);
    }

    @Test
    void req_m2_006_m1TimeoutRejectsBeforeLateResponseAndDoesNotPersist() throws Exception {
        var gate = new CountDownLatch(1);
        availabilityReply = new AvailabilityReply(200, availabilityReply.body(), gate);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> submit("m1-timeout", 60, APPLICANT));
            ResponseEntity<String> response;
            try {
                // HTTP 夹具保持阻塞；仅靠它最终返回成功不能让本测试通过。
                response = result.get(5, TimeUnit.SECONDS);
            } catch (TimeoutException failure) {
                throw new AssertionError("M2 未在有限时间内结束 M1 预校验", failure);
            }
            assertRejected(response, 503, "UPSTREAM_UNAVAILABLE", 3);
        } finally {
            gate.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void req_m2_006_failedPrecheckDoesNotConsumeKeyAndRecoveryRechecksM1() throws Exception {
        AvailabilityReply available = availabilityReply;
        availabilityReply = errorReply(503, "UPSTREAM_UNAVAILABLE");
        assertRejected(submit("m1-recovery", 60, APPLICANT), 503, "UPSTREAM_UNAVAILABLE", 3);
        availabilityReply = available;
        CALLS.clear();
        var response = submit("m1-recovery", 60, APPLICANT);
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(response.getStatusCode().value()).isEqualTo(201);
        softly.assertThat(JSON.readTree(response.getBody()).path("status").asText()).isEqualTo("PENDING_L1");
        softly.assertThat(businessRows()).containsExactly(1L, 1L, 1L, 1L);
        assertM1Read(softly, 1);
        softly.assertAll();
    }

    private AvailabilityReply errorReply(int status, String code) {
        return new AvailabilityReply(status, Map.of("code", code, "message", "M1_TEST_DIAGNOSTIC",
                "traceId", TRACE, "details", Map.of("diagnostic", "M1_TEST_DIAGNOSTIC")), null);
    }

    private void assertRejected(ResponseEntity<String> response, int status, String code, int maxCalls) throws Exception {
        var body = JSON.readTree(response.getBody());
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(response.getStatusCode().value()).isEqualTo(status);
        softly.assertThat(body.path("code").asText()).isEqualTo(code);
        softly.assertThat(body.path("traceId").asText()).isEqualTo(TRACE);
        softly.assertThat(response.getHeaders().getFirst("X-Request-Id")).isEqualTo(TRACE);
        softly.assertThat(body.path("message").asText()).isNotBlank();
        softly.assertThat(body.path("details").isObject()).isTrue();
        softly.assertThat(response.getBody()).doesNotContain("M1_TEST_DIAGNOSTIC", "00000000000");
        softly.assertThat(businessRows()).as("申请、审批节点、记录、回执均不应产生").containsExactly(0L, 0L, 0L, 0L);
        assertM1Read(softly, maxCalls);
        softly.assertAll();
    }

    private void assertM1Read(SoftAssertions softly, int maxCalls) {
        var calls = CALLS.stream().filter(call -> call.path().equals(AVAILABILITY_PATH)).toList();
        softly.assertThat(calls.size()).as("必须向 M1 预校验，最多额外重试两次").isBetween(1, maxCalls);
        softly.assertThat(calls).allSatisfy(call -> {
            assertThat(call.method()).isEqualTo("GET");
            assertThat(call.caller()).isEqualTo("m2-room");
            assertThat(call.serviceCredential()).isTrue();
            assertThat(call.applicantCredential()).isFalse();
            assertThat(call.query()).containsEntry("roomId", Long.toString(ROOM));
            assertThat(OffsetDateTime.parse(call.query().get("from")).toInstant()).isEqualTo(FROM.toInstant());
            assertThat(OffsetDateTime.parse(call.query().get("to")).toInstant()).isEqualTo(FROM.plusHours(1).toInstant());
        });
        // 预检查只读，不能提前占用/释放资源，也不能自行调用座位列表重算冲突。
        softly.assertThat(CALLS).filteredOn(call -> call.path().startsWith("/api/m1/"))
                .allSatisfy(call -> assertThat(call.path()).isEqualTo(AVAILABILITY_PATH));
    }
}
