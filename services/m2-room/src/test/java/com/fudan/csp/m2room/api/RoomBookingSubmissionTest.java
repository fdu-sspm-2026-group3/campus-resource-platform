package com.fudan.csp.m2room.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real M2 HTTP/database; only the three external services are HTTP fixtures. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(RoomBookingSubmissionTest.Time.class)
class RoomBookingSubmissionTest {
    static final Instant NOW = Instant.parse("2026-11-25T02:00:00Z");
    static final ObjectMapper JSON = new ObjectMapper();
    static final RSAKey KEY = key();
    static final List<String> CALLS = new CopyOnWriteArrayList<>();
    static volatile Object duration = 60;
    static volatile int configStatus = 200;
    static volatile int roomStatus = 200;
    static volatile int checkStatus = 200;
    static volatile boolean bookable = true;
    static volatile boolean allowed = true;
    static volatile int blockStatus = 200;
    static final HttpServer EXTERNAL = server();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.fudan.csp.m2room.application.BookingApprovalWriter approvalWriter;
    @Autowired com.fudan.csp.m2room.application.BookingWritebackDispatcher writebacks;

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean Clock submissionClock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + EXTERNAL.getAddress().getPort();
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/jwks");
        registry.add("csp.identity.base-url", () -> base + "/identity");
        registry.add("csp.room.space-base-url", () -> base + "/space");
        registry.add("csp.room.m1-base-url", () -> base + "/m1");
        registry.add("csp.room.service-token", () -> "test-m2-service-token");
        registry.add("csp.room.outbox-scheduling-enabled", () -> "false");
    }

    @AfterAll static void stop() { EXTERNAL.stop(0); }

    @BeforeEach
    void reset() {
        for (String table : List.of("m2_event_outbox", "cancellation_node", "m2_writeback_outbox", "booking_operation_receipt")) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, table))) {
                jdbc.update("DELETE FROM " + table);
            }
        }
        for (String table : List.of("booking_submission_receipt", "approval_record", "approval_node",
                "room_booking", "approval_flow_node", "approval_flow_version")) jdbc.update("DELETE FROM " + table);
        duration = 60; configStatus = 200; roomStatus = 200; checkStatus = 200;
        bookable = true; allowed = true; blockStatus = 200; CALLS.clear();
        Long flow = jdbc.queryForObject("INSERT INTO approval_flow_version(room_id,version_no,is_active)"
                + " VALUES (7,1,true) RETURNING id", Long.class);
        jdbc.update("INSERT INTO approval_flow_node(flow_version_id,level,approver_user_id) VALUES (?,1,2048)", flow);
    }

    @Test void req_m2_002_validSubmissionPersistsAtomicSnapshot() throws Exception {
        var response = submit("create", request());
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        JsonNode body = JSON.readTree(response.getBody());
        assertThat(body.path("status").asText()).isEqualTo("PENDING_L1");
        assertThat(body.path("applicantId").asLong()).isEqualTo(1024);
        assertThat(body.path("approvalChain").get(0).path("approverId").asLong()).isEqualTo(2048);
        assertThat(body.path("conflictCheck").path("bookable").asBoolean()).isTrue();
        assertThat(body.has("contactPhone")).isFalse();
        assertThat(response.getBody()).doesNotContain("00000000000");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
        assertThat(jdbc.queryForMap("SELECT duration_config_key, duration_config_version,"
                + " max_booking_minutes_at_submit FROM room_booking"))
                .containsEntry("duration_config_key", "m2.room.7.max-booking-minutes")
                .containsEntry("duration_config_version", 3L).containsEntry("max_booking_minutes_at_submit", 60);
        assertThat(jdbc.queryForObject("SELECT action FROM approval_record", String.class)).isEqualTo("SUBMITTED");
        assertThat(CALLS).contains("check:Bearer test-m2-service-token:m2-room");
    }

    @Test void req_m2_002_currentLimitControlsNewRequests() throws Exception {
        var twoHours = request(); twoHours.put("timeTo", "2026-11-26T11:00:00+08:00");
        reject(submit("long", twoHours), 400, "INVALID_ARGUMENT");
        duration = 120;
        assertThat(submit("long", twoHours).getStatusCode().value()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT max_booking_minutes_at_submit FROM room_booking",
                Integer.class)).isEqualTo(120);
    }

    @Test void req_m2_002_nonHourAndUnknownIdentityFieldsAreRejected() throws Exception {
        var body = request(); body.put("timeTo", "2026-11-26T09:45:00+08:00");
        reject(submit("fraction", body), 400, "INVALID_ARGUMENT");
        body = request(); body.put("applicantId", 9999);
        reject(submit("spoof", body), 400, "INVALID_ARGUMENT");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_002_missingOrInvalidConfigurationDoesNotCreateRows() throws Exception {
        configStatus = 404;
        reject(submit("missing", request()), 503, "UPSTREAM_UNAVAILABLE");
        configStatus = 200;
        for (Object value : List.of(59, "60", 60.5, 2147483648L)) {
            duration = value;
            reject(submit("bad-config", request()), 503, "UPSTREAM_UNAVAILABLE");
        }
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_003_missingFlowIsNotSilentlyAssigned() throws Exception {
        jdbc.update("UPDATE approval_flow_version SET is_active=false");
        reject(submit("no-flow", request()), 409, "APPROVAL_CHAIN_NOT_CONFIGURED");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_006_conflictOrUnavailableM1DoesNotCreateRows() throws Exception {
        bookable = false;
        reject(submit("conflict", request()), 409, "ROOM_TIME_CONFLICT");
        checkStatus = 503;
        reject(submit("unavailable", request()), 503, "UPSTREAM_UNAVAILABLE");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_002_unknownRoomDoesNotCreateRows() throws Exception {
        roomStatus = 404;
        reject(submit("room-missing", request()), 404, "RESOURCE_NOT_FOUND");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_002_replayPreservesResponseDespiteChangedDependencies() throws Exception {
        var first = submit("replay", request());
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        configStatus = 404; roomStatus = 404; checkStatus = 503;
        jdbc.update("UPDATE approval_flow_node SET approver_user_id=4096");
        CALLS.clear();
        var replay = submit("replay", request());
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(JSON.readTree(replay.getBody())).isEqualTo(JSON.readTree(first.getBody()));
        assertThat(CALLS).containsExactly("authorize");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
    }

    @Test void req_m2_002_sameKeyDifferentBodyIsConflict() throws Exception {
        assertThat(submit("reuse", request()).getStatusCode().value()).isEqualTo(201);
        var changed = request(); changed.put("purpose", "不同的申请用途");
        reject(submit("reuse", changed), 409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
    }

    @Test void req_m2_001_replayStillRequiresCurrentPermission() throws Exception {
        assertThat(submit("revoked", request()).getStatusCode().value()).isEqualTo(201);
        allowed = false;
        reject(submit("revoked", request()), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
    }

    @Test void req_m2_002_concurrentSameKeyCreatesOneBooking() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        try {
            var work = new ArrayList<java.util.concurrent.Future<ResponseEntity<String>>>();
            for (int i = 0; i < 4; i++) work.add(executor.submit(() -> submit("concurrent", request())));
            JsonNode first = null;
            for (var future : work) {
                var result = future.get(20, TimeUnit.SECONDS);
                assertThat(result.getStatusCode().value()).isEqualTo(201);
                JsonNode body = JSON.readTree(result.getBody());
                if (first == null) first = body;
                assertThat(body).isEqualTo(first);
            }
            assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
        } finally { executor.shutdownNow(); }
    }

    @Test void req_m2_002_receiptFailureRollsBackEntireSubmission() throws Exception {
        jdbc.execute("ALTER TABLE booking_submission_receipt ADD CONSTRAINT test_reject_receipt CHECK (false)");
        try {
            reject(submit("rollback", request()), 500, "INTERNAL_ERROR");
            assertThat(counts()).containsOnly(0L);
        } finally { jdbc.execute("ALTER TABLE booking_submission_receipt DROP CONSTRAINT test_reject_receipt"); }
    }

    @Test void req_m2_003_designatedApproverApprovesAndBlocksOnlyRequestedTime() throws Exception {
        long id = createBooking("approve");
        CALLS.clear();
        var response = operation(id, "approve", "approved", 2048, Map.of("opinion", "同意"));
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(JSON.readTree(response.getBody()).path("status").asText()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT status FROM approval_node WHERE booking_id=?",
                String.class, id)).isEqualTo("APPROVED");
        JsonNode payload = JSON.readTree(CALLS.stream().filter(c -> c.startsWith("block:"))
                .findFirst().orElseThrow().substring(6));
        assertThat(payload.path("source").asText()).isEqualTo("M2_APPROVAL");
        assertThat(payload.path("sourceRef").asText()).isEqualTo(String.valueOf(id));
        assertThat(Instant.parse(payload.path("timeFrom").asText())).isEqualTo(Instant.parse("2026-11-26T01:00:00Z"));
        assertThat(Instant.parse(payload.path("timeTo").asText())).isEqualTo(Instant.parse("2026-11-26T02:00:00Z"));
        assertThat(payload.path("requestedBy").asLong()).isEqualTo(2048);
        assertThat(jdbc.queryForObject("SELECT status FROM m2_writeback_outbox", String.class)).isEqualTo("SENT");
    }

    @Test void req_m2_003_wrongApproverAndRevokedPermissionCannotAdvance() throws Exception {
        long id = createBooking("wrong");
        reject(operation(id, "approve", "wrong-person", 4096, Map.of()), 403, "NOT_CURRENT_APPROVER");
        allowed = false;
        reject(operation(id, "approve", "revoked-approver", 2048, Map.of()), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, id))
                .isEqualTo("PENDING_L1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE booking_id=?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test void req_m2_006_approvalRechecksConflictWithoutChangingPendingApplication() throws Exception {
        long id = createBooking("late-conflict");
        bookable = false;
        CALLS.clear();
        reject(operation(id, "approve", "late-check", 2048, Map.of()), 409, "ROOM_TIME_CONFLICT");
        assertThat(CALLS).contains("check:Bearer test-m2-service-token:m2-room");
        assertPendingWithoutApprovalEffects(id);
        bookable = true;
        CALLS.clear();
        assertThat(operation(id, "approve", "late-check", 2048, Map.of()).getStatusCode().value()).isEqualTo(200);
        assertThat(CALLS).contains("check:Bearer test-m2-service-token:m2-room");
        assertThat(CALLS.indexOf("check:Bearer test-m2-service-token:m2-room"))
                .isLessThan(CALLS.indexOf(CALLS.stream().filter(c -> c.startsWith("block:")).findFirst().orElseThrow()));
    }

    @Test void req_m2_006_unavailablePrecheckDoesNotAcceptApprovalButSuccessfulReplaySkipsM1() throws Exception {
        long id = createBooking("precheck-unavailable");
        checkStatus = 503;
        reject(operation(id, "approve", "precheck-key", 2048, Map.of()), 503, "UPSTREAM_UNAVAILABLE");
        assertPendingWithoutApprovalEffects(id);
        checkStatus = 200;
        var first = operation(id, "approve", "precheck-key", 2048, Map.of());
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        checkStatus = 503; bookable = false;
        CALLS.clear();
        var replay = operation(id, "approve", "precheck-key", 2048, Map.of());
        assertThat(replay.getStatusCode()).isEqualTo(first.getStatusCode());
        assertThat(JSON.readTree(replay.getBody())).isEqualTo(JSON.readTree(first.getBody()));
        assertThat(CALLS).containsExactly("authorize");
        reject(operation(id, "approve", "other-key", 2048, Map.of()), 409, "BOOKING_ALREADY_FINALIZED");
    }

    @Test void req_m2_006_wrongApproverDoesNotQueryAvailability() throws Exception {
        long id = createBooking("precheck-forbidden");
        CALLS.clear();
        reject(operation(id, "approve", "wrong", 4096, Map.of()), 403, "NOT_CURRENT_APPROVER");
        assertThat(CALLS).containsExactly("authorize");
        assertPendingWithoutApprovalEffects(id);
    }

    private void assertPendingWithoutApprovalEffects(long id) {
        assertThat(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, id))
                .isEqualTo("PENDING_L1");
        assertThat(jdbc.queryForObject("SELECT status FROM approval_node WHERE booking_id=?", String.class, id))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE booking_id=?", Integer.class, id))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_operation_receipt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_writeback_outbox", Integer.class)).isZero();
        assertThat(CALLS.stream().filter(c -> c.startsWith("block:"))).isEmpty();
    }

    @Test void req_m2_004_rejectionRequiresReasonAndHasNoPrematureRelease() throws Exception {
        long id = createBooking("reject");
        reject(operation(id, "reject", "short", 2048, Map.of("reason", "太短")), 400, "REJECT_REASON_REQUIRED");
        var result = operation(id, "reject", "reason", 2048, Map.of("reason", "  申请用途说明不够充分  "));
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(JSON.readTree(result.getBody()).path("status").asText()).isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT opinion FROM approval_record WHERE action='REJECTED'",
                String.class)).isEqualTo("申请用途说明不够充分");
        assertThat(CALLS.stream().filter(c -> c.startsWith("block:") || c.startsWith("release:"))).isEmpty();
    }

    @Test void req_m2_007_onlyApplicantCancelsPendingAndFinalizedCannotBeCancelled() throws Exception {
        long id = createBooking("cancel");
        reject(operation(id, "cancel", "other", 2048, null), 403, "FORBIDDEN_MISSING_PERMISSION");
        var result = operation(id, "cancel", "owner", 1024, null);
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(JSON.readTree(result.getBody()).path("status").asText()).isEqualTo("CANCELLED");
        long approved = createBooking("final-cancel");
        assertThat(operation(approved, "approve", "finish", 2048, Map.of()).getStatusCode().value()).isEqualTo(200);
        reject(operation(approved, "reject", "late", 2048, Map.of("reason", "通过以后再次驳回")),
                409, "BOOKING_ALREADY_FINALIZED");
        reject(operation(approved, "cancel", "final", 1024, null), 409, "BOOKING_ALREADY_FINALIZED");
        assertThat(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, approved)).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellation_node WHERE booking_id=?", Integer.class, approved)).isZero();
    }

    @Test void req_m2_003_operationReplayHasOneRecordAndOneBlock() throws Exception {
        long id = createBooking("operation-replay");
        var first = operation(id, "approve", "same", 2048, Map.of());
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        var second = operation(id, "approve", "same", 2048, Map.of());
        assertThat(second.getStatusCode()).isEqualTo(first.getStatusCode());
        assertThat(JSON.readTree(second.getBody())).isEqualTo(JSON.readTree(first.getBody()));
        assertThat(CALLS.stream().filter(c -> c.startsWith("block:")).count()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE booking_id=?", Integer.class, id))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action='SYNC_CONFIRMED' AND actor_type='SYSTEM'",
                Integer.class)).isEqualTo(1);
        reject(operation(id, "approve", "same", 2048, Map.of("opinion", "不同意见")), 409,
                "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
    }

    @Test void req_x_007_unavailableM1KeepsCommittedApprovalAndOriginalWriteback() throws Exception {
        long id = createBooking("pending");
        blockStatus = 503;
        var result = operation(id, "approve", "pending-block", 2048, Map.of());
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        assertThat(JSON.readTree(result.getBody()).path("code").asText()).isEqualTo("DOWNSTREAM_SYNC_PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, id)).isEqualTo("APPROVAL_PENDING_SYNC");
        assertThat(jdbc.queryForObject("SELECT status FROM m2_writeback_outbox", String.class)).isEqualTo("PENDING");
        JsonNode stored = JSON.readTree(jdbc.queryForObject("SELECT payload::text FROM m2_writeback_outbox", String.class));
        assertThat(stored.path("requestedBy").asLong()).isEqualTo(2048);
        assertThat(stored.path("sourceRef").asText()).isEqualTo(String.valueOf(id));
        blockStatus = 200;
        assertThat(writebacks.dispatchDue(NOW.plusSeconds(1))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM m2_writeback_outbox", String.class)).isEqualTo("SENT");
        var replay = operation(id, "approve", "pending-block", 2048, Map.of());
        assertThat(replay.getStatusCode().value()).isEqualTo(202);
        assertThat(JSON.readTree(replay.getBody())).isEqualTo(JSON.readTree(result.getBody()));
        assertThat(JSON.readTree(get("/room-bookings/" + id, 1024).getBody())
                .path("syncStatus").asText()).isEqualTo("SYNCED");
    }

    @Test void req_x_007_committedApprovalRecoversWithoutFirstHttp() throws Exception {
        long id = createBooking("crash-approval");
        CALLS.clear();
        approvalWriter.apply(id, 2048, "approve", "crash", "a".repeat(64), null,
                "11111111-1111-4111-8111-111111111111");
        assertThat(CALLS).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, id))
                .isEqualTo("APPROVAL_PENDING_SYNC");
        assertThat(writebacks.dispatchDue(NOW.plusSeconds(1))).isEqualTo(1);
        assertThat(CALLS.stream().filter(c -> c.startsWith("block:")).count()).isEqualTo(1);
    }

    @Test void req_x_007_outboxFailureRollsBackApprovalAndTimeline() throws Exception {
        long id = createBooking("approval-rollback");
        jdbc.execute("ALTER TABLE m2_writeback_outbox ADD CONSTRAINT test_no_writeback CHECK(false)");
        try {
            reject(operation(id, "approve", "rollback", 2048, Map.of()), 500, "INTERNAL_ERROR");
            assertThat(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, id))
                    .isEqualTo("PENDING_L1");
            assertThat(jdbc.queryForObject("SELECT status FROM approval_node WHERE booking_id=?", String.class, id))
                    .isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE booking_id=?", Integer.class, id))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_operation_receipt", Integer.class)).isZero();
        } finally { jdbc.execute("ALTER TABLE m2_writeback_outbox DROP CONSTRAINT test_no_writeback"); }
    }

    @Test void req_m2_003_concurrentApprovalAndRejectionHaveOneWinner() throws Exception {
        long id = createBooking("approval-race");
        var executor = Executors.newFixedThreadPool(2);
        try {
            var approve = executor.submit(() -> operation(id, "approve", "race-approve", 2048, Map.of()));
            var reject = executor.submit(() -> operation(id, "reject", "race-reject", 2048, Map.of("reason", "申请用途不合要求")));
            var statuses = List.of(approve.get(20, TimeUnit.SECONDS).getStatusCode().value(),
                    reject.get(20, TimeUnit.SECONDS).getStatusCode().value());
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE booking_id=?", Integer.class, id))
                    .isEqualTo("APPROVED".equals(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, id)) ? 3 : 2);
        } finally { executor.shutdownNow(); }
    }

    @Test void req_m2_003_adminFlowConfigurationUsesRealReferencesAndPreservesOldSnapshot() throws Exception {
        long before = createBooking("before-flow-update");
        var headers = new HttpHeaders(); headers.setBearerAuth(token(2048));
        headers.setContentType(MediaType.APPLICATION_JSON); headers.set("Idempotency-Key", "flow-config");
        var entity = new HttpEntity<>(Map.of("approverId", 4096), headers);
        var first = http.exchange("/api/m2/v1/approval-flows/7", HttpMethod.PUT, entity, String.class);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(JSON.readTree(first.getBody()).path("approverId").asLong()).isEqualTo(4096);
        var replay = http.exchange("/api/m2/v1/approval-flows/7", HttpMethod.PUT, entity, String.class);
        assertThat(JSON.readTree(replay.getBody())).isEqualTo(JSON.readTree(first.getBody()));
        assertThat(jdbc.queryForObject("SELECT approver_user_id FROM approval_node WHERE booking_id=?",
                Long.class, before)).isEqualTo(2048);
        long after = createBooking("after-flow-update");
        assertThat(jdbc.queryForObject("SELECT approver_user_id FROM approval_node WHERE booking_id=?",
                Long.class, after)).isEqualTo(4096);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_flow_version WHERE is_active", Integer.class))
                .isEqualTo(1);
    }

    @Test void req_m2_007_queriesAreScopedAndTimelineContainsBusinessActionsOnly() throws Exception {
        long id = createBooking("query");
        operation(id, "reject", "query-reject", 2048, Map.of("reason", "用途不符合申请要求"));
        var detail = get("/room-bookings/" + id, 1024);
        assertThat(detail.getStatusCode().value()).isEqualTo(200);
        assertThat(detail.getBody()).doesNotContain("00000000000", "contactPhone\"");
        reject(get("/room-bookings/" + id, 4096), 403, "FORBIDDEN_MISSING_PERMISSION");
        var page = JSON.readTree(get("/room-bookings", 4096).getBody());
        assertThat(page.path("total").asLong()).isZero();
        assertThat(page.path("items").size()).isZero();
        var timeline = JSON.readTree(get("/room-bookings/" + id + "/timeline", 1024).getBody());
        assertThat(timeline.path("records").size()).isEqualTo(2);
        assertThat(timeline.path("records").get(0).path("action").asText()).isEqualTo("SUBMITTED");
        assertThat(timeline.path("records").get(1).path("action").asText()).isEqualTo("REJECTED");
    }

    private long createBooking(String key) throws Exception {
        var response = submit(key, request());
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return JSON.readTree(response.getBody()).path("bookingId").asLong();
    }

    private ResponseEntity<String> operation(long id, String action, String key, long subject, Object body) throws Exception {
        var headers = new HttpHeaders(); headers.setBearerAuth(token(subject));
        headers.setContentType(MediaType.APPLICATION_JSON); headers.set("Idempotency-Key", key);
        return http.postForEntity("/api/m2/v1/room-bookings/" + id + ":" + action,
                new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> get(String path, long subject) throws Exception {
        var headers = new HttpHeaders(); headers.setBearerAuth(token(subject));
        return http.exchange("/api/m2/v1" + path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private Map<String, Object> request() {
        return new LinkedHashMap<>(Map.of("roomId", 7, "date", "2026-11-26",
                "timeFrom", "2026-11-26T09:00:00+08:00", "timeTo", "2026-11-26T10:00:00+08:00",
                "purpose", "课程小组讨论", "expectedAttendees", 2, "contactPhone", "00000000000"));
    }

    private ResponseEntity<String> submit(String key, Map<String, Object> body) throws Exception {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token());
        headers.set("Idempotency-Key", key);
        return http.postForEntity("/api/m2/v1/room-bookings", new HttpEntity<>(body, headers), String.class);
    }

    private void reject(ResponseEntity<String> result, int status, String code) throws Exception {
        assertThat(result.getStatusCode().value()).isEqualTo(status);
        JsonNode body = JSON.readTree(result.getBody());
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("traceId").asText()).isNotBlank();
        assertThat(result.getBody()).doesNotContain("00000000000", "test-m2-service-token");
    }

    private List<Long> counts() {
        return List.of("room_booking", "approval_node", "approval_record", "booking_submission_receipt")
                .stream().map(table -> jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class)).toList();
    }

    private static String token() throws Exception {
        return token(1024);
    }

    private static String token(long subject) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("submission").build(),
                new JWTClaimsSet.Builder().subject(String.valueOf(subject)).issueTime(Date.from(NOW.minusSeconds(10)))
                        .expirationTime(Date.from(NOW.plusSeconds(3600))).build());
        jwt.sign(new RSASSASigner(KEY));
        return jwt.serialize();
    }

    private static RSAKey key() {
        try { return new RSAKeyGenerator(2048).keyID("submission").generate(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/jwks", e -> respond(e, 200, Map.of("keys", List.of(KEY.toPublicJWK().toJSONObject()))));
            server.createContext("/identity/authorize", e -> {
                CALLS.add("authorize");
                JsonNode request = JSON.readTree(e.getRequestBody().readAllBytes());
                boolean granted = allowed && (!"IDENTITY_MANAGE".equals(request.path("permission").asText())
                        || request.path("subjectId").asLong() == 2048);
                respond(e, 200, Map.of("allowed", granted, "reason", granted ? "ALLOWED" : "DENIED",
                        "matchedRoles", List.of()));
            });
            server.createContext("/identity/configs/", e -> {
                CALLS.add("config");
                respond(e, configStatus, Map.of("key", "m2.room.7.max-booking-minutes",
                        "value", duration, "version", 3));
            });
            server.createContext("/space/rooms/7", e -> {
                CALLS.add("room"); respond(e, roomStatus, Map.of("roomId", 7, "name", "测试教室",
                        "location", "测试楼", "departmentId", 12, "capacity", 2, "active", true));
            });
            server.createContext("/m1/availability-check", e -> {
                CALLS.add("check:" + e.getRequestHeaders().getFirst("Authorization") + ":"
                        + e.getRequestHeaders().getFirst("X-Caller-Service"));
                respond(e, checkStatus, Map.of("roomId", 7, "bookable", bookable,
                        "conflicts", List.of(), "totalSeats", 2, "occupiedSeats", 0));
            });
            server.createContext("/m1/room-blocks:claim", e -> {
                String text = new String(e.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                CALLS.add("block:" + text);
                JsonNode request = JSON.readTree(text);
                respond(e, blockStatus, Map.of("blockId", 1, "roomId", request.path("roomId").asLong(),
                        "affectedSeatCount", 2, "alreadyApplied", false, "status", "ACTIVE", "source", "M2_APPROVAL",
                        "sourceRef", request.path("sourceRef").asText(), "stateLogCount", 2));
            });
            server.start(); return server;
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    private static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
