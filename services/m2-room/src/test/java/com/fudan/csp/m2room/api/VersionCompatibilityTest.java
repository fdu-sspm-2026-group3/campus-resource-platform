package com.fudan.csp.m2room.api;

import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import static org.assertj.core.api.Assertions.assertThat;

class VersionCompatibilityTest extends CompleteWorkflowFixture {
    ResponseEntity<String> v1(String path, HttpMethod method, long actor, String key, Object body) throws Exception {
        var h = new HttpHeaders(); h.setBearerAuth(token(actor)); h.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) h.set("Idempotency-Key", key);
        return http.exchange("/api/m2/v1" + path, method, new HttpEntity<>(body, h), String.class);
    }
    @Test void req_m2_007_v1ApprovedCancelRemainsConflictAndV2RunsOriginalChain() throws Exception {
        long id = submit("versions");
        ok(action(id, 20, "approve", "approve", Map.of()), 200);
        error(v1("/room-bookings/" + id + ":cancel", HttpMethod.POST, 10, "old-cancel", Map.of()),
                409, "BOOKING_ALREADY_FINALIZED");
        assertThat(detail(id).path("status").asText()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellation_node", Integer.class)).isZero();
        var started = ok(action(id, 10, "cancel", "new-cancel", Map.of()), 200);
        assertThat(started.path("status").asText()).isEqualTo("CANCEL_PENDING_L1");
        var old = ok(v1("/room-bookings/" + id, HttpMethod.GET, 10, null, null), 200);
        assertThat(old.path("status").asText()).isEqualTo("APPROVED");
        assertThat(old.has("currentLevel")).isFalse();
        assertThat(old.has("cancellationChain")).isFalse();
        error(v1("/room-bookings/" + id + ":approve", HttpMethod.POST, 20, "old-approve", Map.of()),
                409, "BOOKING_ALREADY_FINALIZED");
        error(v1("/room-bookings/" + id + ":reject", HttpMethod.POST, 20, "old-reject", Map.of("reason", "不能用旧入口审批撤销")),
                409, "BOOKING_ALREADY_FINALIZED");
        assertThat(detail(id).path("status").asText()).isEqualTo("CANCEL_PENDING_L1");
        assertThat(ok(action(id, 20, "approve", "new-approve", Map.of()), 200).path("status").asText()).isEqualTo("CANCELLED");
    }
    @Test void req_m2_006_v1UnknownClaimIsPendingAndOriginalReceiptSurvivesRecovery() throws Exception {
        long id = submit("unknown"); claimStatus = 503;
        var first = ok(v1("/room-bookings/" + id + ":approve", HttpMethod.POST, 20, "approval-key", Map.of()), 202);
        assertThat(first.path("code").asText()).isEqualTo("DOWNSTREAM_SYNC_PENDING");
        assertThat(first.path("details").path("status").asText()).isEqualTo("PENDING_L1");
        assertThat(first.path("details").path("syncStatus").asText()).isEqualTo("PENDING");
        var old = ok(v1("/room-bookings/" + id, HttpMethod.GET, 10, null, null), 200);
        assertThat(old.path("status").asText()).isEqualTo("PENDING_L1");
        assertThat(old.path("currentLevel").asInt()).isEqualTo(1);
        assertThat(old.path("approvalChain").get(0).path("status").asText()).isEqualTo("PENDING");
        assertThat(detail(id).path("status").asText()).isEqualTo("APPROVAL_PENDING_SYNC");
        error(v1("/room-bookings/" + id + ":cancel", HttpMethod.POST, 10, "cannot-cancel-claim", Map.of()),
                409, "BOOKING_ALREADY_FINALIZED");
        claimStatus = 200;
        contextDispatcher().dispatchDue(NOW.plusSeconds(1));
        assertThat(ok(v1("/room-bookings/" + id, HttpMethod.GET, 10, null, null), 200).path("status").asText()).isEqualTo("APPROVED");
        assertThat(ok(v1("/room-bookings/" + id + ":approve", HttpMethod.POST, 20, "approval-key", Map.of()), 202)).isEqualTo(first);
    }
    @org.springframework.beans.factory.annotation.Autowired com.fudan.csp.m2room.application.BookingWritebackDispatcher writeback;
    com.fudan.csp.m2room.application.BookingWritebackDispatcher contextDispatcher() { return writeback; }

    @Test void req_m2_008_v1TimelineNeverForgesOrDropsNewActions() throws Exception {
        long id = submit("timeline");
        assertThat(ok(v1("/room-bookings/" + id + "/timeline", HttpMethod.GET, 10, null, null), 200).path("records").size()).isEqualTo(1);
        ok(action(id, 20, "transfer", "transfer", Map.of("approverId", 21, "reason", "真实权限人员变更")), 200);
        var full = ok(call("/room-bookings/" + id + "/timeline", HttpMethod.GET, 10, null, null), 200);
        var old = ok(v1("/room-bookings/" + id + "/timeline", HttpMethod.GET, 10, null, null), 409);
        assertThat(old.path("code").asText()).isEqualTo("CONFLICT");
        assertThat(old.path("details").path("reason").asText()).isEqualTo("VERSION_UPGRADE_REQUIRED");
        assertThat(old.path("details").path("records")).isEqualTo(full.path("records"));
        assertThat(old.path("details").path("path").asText()).isEqualTo("/api/m2/v2/room-bookings/" + id + "/timeline");
    }
    @Test void req_m2_003_v1ErrorDomainAndNewOperationsRemainVersioned() throws Exception {
        rules("ambiguous", rule("ANY", "ANY", 1, 60, 120, 2), rule("ANY", "ANY", 1, 60, 120, 2));
        var body = Map.of("roomId", 7, "date", "2026-11-26", "timeFrom", "2026-11-26T09:00:00+08:00",
                "timeTo", "2026-11-26T10:00:00+08:00", "purpose", "课程讨论", "expectedAttendees", 2, "contactPhone", "00000000000");
        error(v1("/room-bookings", HttpMethod.POST, 10, "old-submit", body), 409, "APPROVAL_CHAIN_NOT_CONFIGURED");
        error(call("/room-bookings", HttpMethod.POST, 10, "new-submit", body), 409, "APPROVAL_RULE_AMBIGUOUS");
        assertThat(v1("/approval-rules", HttpMethod.GET, 99, null, null).getStatusCode().value()).isEqualTo(404);
    }
    @Test void req_m2_003_v1StatusFilterProjectsBeforePagination() throws Exception {
        long pending = submit("pending"); claimStatus = 503;
        ok(action(pending, 20, "approve", "unknown", Map.of()), 202);
        long approved = submit("approved"); claimStatus = 200;
        ok(action(approved, 20, "approve", "approved", Map.of()), 200);
        ok(action(approved, 10, "cancel", "cancel-chain", Map.of()), 200);
        JsonNode rows = ok(v1("/room-bookings?status=APPROVED&pageSize=1", HttpMethod.GET, 10, null, null), 200);
        assertThat(rows.path("total").asInt()).isEqualTo(1);
        assertThat(rows.path("items").get(0).path("bookingId").asLong()).isEqualTo(approved);
        assertThat(rows.path("items").get(0).path("status").asText()).isEqualTo("APPROVED");
        rows = ok(v1("/room-bookings?status=PENDING_L1&pageSize=1", HttpMethod.GET, 10, null, null), 200);
        assertThat(rows.path("total").asInt()).isEqualTo(1);
        assertThat(rows.path("items").get(0).path("bookingId").asLong()).isEqualTo(pending);
        assertThat(rows.path("items").get(0).path("status").asText()).isEqualTo("PENDING_L1");
    }
}
