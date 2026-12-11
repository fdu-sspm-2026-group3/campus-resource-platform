package com.fudan.csp.m2room.api;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import static org.assertj.core.api.Assertions.assertThat;

class WorkflowEventsTest extends CompleteWorkflowFixture {
    @Test void req_m2_008_invalidTraceHeaderIsNormalizedBeforePersistentAudit() throws Exception {
        var headers = new org.springframework.http.HttpHeaders();
        headers.setBearerAuth(token(10)); headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "bad-trace"); headers.set("X-Request-Id", "not-a-uuid");
        var body = Map.of("roomId", 7, "date", "2026-11-26", "timeFrom", "2026-11-26T09:00:00+08:00",
                "timeTo", "2026-11-26T10:00:00+08:00", "purpose", "课程讨论", "expectedAttendees", 2, "contactPhone", "00000000000");
        ok(http.postForEntity("/api/m2/v1/room-bookings", new org.springframework.http.HttpEntity<>(body, headers), String.class), 201);
        String requestId = JSON.readTree(jdbc.queryForObject("SELECT payload::text FROM m2_event_outbox WHERE channel='AUDIT'",
                String.class)).path("requestId").asText();
        assertThat(UUID.fromString(requestId).toString()).isEqualTo(requestId);
        assertThat(requestId).isNotEqualTo("not-a-uuid");
    }
    @Test void req_m2_009_eventOutboxFailureRollsBackSubmissionAndApprovalReceipts() throws Exception {
        jdbc.execute("ALTER TABLE m2_event_outbox ADD CONSTRAINT test_no_event CHECK(false)");
        try {
            var r = call("/room-bookings", HttpMethod.POST, 10, "no-event", Map.of("roomId", 7, "date", "2026-11-26",
                    "timeFrom", "2026-11-26T09:00:00+08:00", "timeTo", "2026-11-26T10:00:00+08:00",
                    "purpose", "课程讨论", "expectedAttendees", 2, "contactPhone", "00000000000"));
            error(r, 500, "INTERNAL_ERROR");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_booking", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_submission_receipt", Integer.class)).isZero();
        } finally { jdbc.execute("ALTER TABLE m2_event_outbox DROP CONSTRAINT test_no_event"); }
        long id = submit("valid");
        jdbc.execute("ALTER TABLE m2_event_outbox ADD CONSTRAINT test_no_new_event CHECK(id<0) NOT VALID");
        try {
            error(action(id, 20, "approve", "no-event-approval", Map.of()), 500, "INTERNAL_ERROR");
            assertThat(detail(id).path("status").asText()).isEqualTo("PENDING_L1");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_operation_receipt", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_writeback_outbox", Integer.class)).isZero();
        } finally { jdbc.execute("ALTER TABLE m2_event_outbox DROP CONSTRAINT test_no_new_event"); }
    }
    @Test void req_m2_008_managerCurrentPermissionAllowsTakeoverDetailAndTimeline() throws Exception {
        long id = submit("manager-query");
        denyPermission = "ROOM_BOOKING_APPROVE";
        assertThat(ok(call("/room-bookings/" + id, HttpMethod.GET, 99, null, null), 200).path("bookingId").asLong()).isEqualTo(id);
        assertThat(ok(call("/room-bookings/" + id + "/timeline", HttpMethod.GET, 99, null, null), 200).path("records").size()).isEqualTo(1);
        denyPermission = "IDENTITY_MANAGE";
        error(call("/room-bookings/" + id, HttpMethod.GET, 99, null, null), 403, "FORBIDDEN_MISSING_PERMISSION");
    }
    @Test void req_m2_009_submissionAndEveryActionPersistContractEventsAtomically() throws Exception {
        long id = submit("events");
        assertThat(jdbc.queryForObject("SELECT to_regclass('m2_event_outbox') IS NOT NULL", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE booking_id=?", Integer.class, id)).isEqualTo(3);
        ok(action(id, 20, "approve", "approve", Map.of()), 200);
        var bodies = jdbc.queryForList("SELECT payload::text FROM m2_event_outbox WHERE channel='NOTIFY'", String.class);
        assertThat(bodies).allSatisfy(text -> {
            try {
                var b = JSON.readTree(text);
                assertThat(b.path("templateCode").asText()).isEqualTo("M2_WORKFLOW_EVENT");
                assertThat(b.path("recipients").get(0).path("userId").asLong()).isPositive();
                assertThat(b.path("variables").path("bookingId").asText()).isEqualTo("" + id);
                assertThat(b.path("variables").path("roomName").asText()).isEqualTo("教学楼 701");
                assertThat(text).doesNotContain("contactPhone", "username", "test-m2-service");
            } catch (Exception e) { throw new AssertionError(e); }
        });
        long count = jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox", Long.class);
        ok(action(id, 20, "approve", "approve", Map.of()), 200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox", Long.class)).isEqualTo(count);
    }
    @Test void req_x_007_managerCompensationCurrentPermissionIdempotencyAndCausality() throws Exception {
        long id = submit("dead"); claimStatus = 503;
        ok(action(id, 20, "approve", "approve", Map.of()), 202);
        long outbox = jdbc.queryForObject("SELECT id FROM m2_writeback_outbox WHERE booking_id=?", Long.class, id);
        jdbc.update("UPDATE m2_writeback_outbox SET status='DEAD'");
        denyPermission = "IDENTITY_MANAGE";
        error(call("/compensations", HttpMethod.GET, 99, null, null), 403, "FORBIDDEN_MISSING_PERMISSION");
        error(call("/compensations/" + outbox + ":retry", HttpMethod.POST, 99, "retry", Map.of("kind", "RESOURCE")),
                403, "FORBIDDEN_MISSING_PERMISSION");
        denyPermission = "";
        assertThat(ok(call("/compensations", HttpMethod.GET, 99, null, null), 200).path("items").size()).isPositive();
        var first = ok(call("/compensations/" + outbox + ":retry", HttpMethod.POST, 99, "retry", Map.of("kind", "RESOURCE")), 200);
        assertThat(jdbc.queryForObject("SELECT status FROM m2_writeback_outbox WHERE id=?", String.class, outbox)).isEqualTo("PENDING");
        assertThat(ok(call("/compensations/" + outbox + ":retry", HttpMethod.POST, 99, "retry", Map.of("kind", "RESOURCE")), 200)).isEqualTo(first);
        denyPermission = "IDENTITY_MANAGE";
        error(call("/compensations/" + outbox + ":retry", HttpMethod.POST, 99, "retry", Map.of("kind", "RESOURCE")),
                403, "FORBIDDEN_MISSING_PERMISSION");
        denyPermission = "";
        jdbc.update("UPDATE m2_writeback_outbox SET status='DEAD'");
        jdbc.update("UPDATE room_booking SET status='REJECTED' WHERE id=?", id);
        error(call("/compensations/" + outbox + ":retry", HttpMethod.POST, 99, "stale", Map.of("kind", "RESOURCE")),
                409, "COMPENSATION_CAUSALITY_CONFLICT");
    }
}
