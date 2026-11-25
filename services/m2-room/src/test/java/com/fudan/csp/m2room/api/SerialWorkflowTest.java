package com.fudan.csp.m2room.api;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SerialWorkflowTest extends CompleteWorkflowFixture {
    @Test void req_m2_003_nextLevelActivatesFromClockWithSnapshotTimeout() throws Exception {
        rules("serial", rule("ANY", "ANY", 1, 1, 240, 3, 7));
        long id = submit("serial");
        error(action(id, 21, "approve", "early", Map.of()), 403, "NOT_CURRENT_APPROVER");
        INSTANT.set(NOW.plusSeconds(60));
        var next = ok(action(id, 20, "approve", "one", Map.of()), 200);
        assertThat(next.path("status").asText()).isEqualTo("PENDING_L2");
        assertThat(next.path("approvalChain").get(1).path("deadlineAt").asText()).isEqualTo(NOW.plusSeconds(480).toString());
        assertThat(WRITES.stream().filter(w -> w.contains("room-blocks"))).isEmpty();
        denyPermission = "ROOM_BOOKING_APPROVE";
        error(action(id, 21, "approve", "revoked", Map.of()), 403, "FORBIDDEN_MISSING_PERMISSION");
    }
    @Test void req_m2_005_exactDeadlineExpiresWithoutApproveOrClaim() throws Exception {
        rules("expiry", rule("ANY", "ANY", 1, 1, 240, 3));
        long id = submit("expiry");
        INSTANT.set(NOW.plusSeconds(180));
        error(action(id, 20, "approve", "deadline", Map.of()), 409, "BOOKING_ALREADY_FINALIZED");
        assertThat(detail(id).path("status").asText()).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action='EXPIRED'", Integer.class)).isEqualTo(1);
        assertThat(WRITES.stream().filter(w -> w.contains("room-blocks"))).isEmpty();
    }
    @Test void req_m2_008_transferAndTakeoverPreserveOriginalAndDeadline() throws Exception {
        rules("transfer", rule("ANY", "ANY", 1, 1, 240, 5));
        long id = submit("transfer");
        var body = Map.of("approverId", 30, "reason", "请新审批人处理");
        error(action(id, 21, "transfer", "other", body), 403, "NOT_CURRENT_APPROVER");
        denySubject = 30;
        error(action(id, 20, "transfer", "denied", body), 403, "FORBIDDEN_MISSING_PERMISSION");
        denySubject = 0;
        var moved = ok(action(id, 20, "transfer", "move", body), 200);
        var timeline = ok(call("/room-bookings/" + id + "/timeline", org.springframework.http.HttpMethod.GET, 10, null, null), 200);
        assertThat(timeline.path("records").get(1).path("details").path("fromApproverId").asLong()).isEqualTo(20);
        assertThat(timeline.path("records").get(1).path("details").path("toApproverId").asLong()).isEqualTo(30);
        assertThat(moved.path("approvalChain").get(0).path("approverId").asLong()).isEqualTo(20);
        assertThat(moved.path("approvalChain").get(0).path("assignedApproverId").asLong()).isEqualTo(30);
        assertThat(moved.path("approvalChain").get(0).path("deadlineAt").asText()).isEqualTo(NOW.plusSeconds(300).toString());
        assertThat(ok(action(id, 20, "transfer", "move", body), 200)).isEqualTo(moved);
        denyPermission = "IDENTITY_MANAGE";
        error(action(id, 99, "takeover", "admin", Map.of("approverId", 31, "reason", "原审批账号停用")), 403, "FORBIDDEN_MISSING_PERMISSION");
        denyPermission = "";
        ok(action(id, 99, "takeover", "admin", Map.of("approverId", 31, "reason", "原审批账号停用")), 200);
        error(action(id, 30, "approve", "old", Map.of()), 403, "NOT_CURRENT_APPROVER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action IN ('TRANSFERRED','TAKEN_OVER')", Integer.class)).isEqualTo(2);
    }
    @Test void req_m2_007_approvedCancellationUsesOriginalChainOnlyFinalReleases() throws Exception {
        rules("cancel", rule("ANY", "ANY", 1, 1, 240, 5, 7));
        long id = submit("cancel");
        ok(action(id, 20, "approve", "one", Map.of()), 200);
        ok(action(id, 21, "approve", "two", Map.of()), 200);
        rules("changed", rule("ANY", "ANY", 1, 1, 240, 30));
        var pending = ok(action(id, 10, "cancel", "cancel", Map.of()), 200);
        assertThat(pending.path("status").asText()).isEqualTo("CANCEL_PENDING_L1");
        var page = ok(call("/room-bookings?status=CANCEL_PENDING_L1", org.springframework.http.HttpMethod.GET, 20, null, null), 200);
        assertThat(page.path("total").asLong()).isEqualTo(1);
        assertThat(pending.path("cancellationChain").size()).isEqualTo(2);
        assertThat(pending.path("cancellationChain").get(1).path("timeoutMinutes").asInt()).isEqualTo(7);
        error(action(id, 10, "cancel", "cancel-bypass", Map.of()), 409, "BOOKING_ALREADY_FINALIZED");
        assertThat(detail(id).path("status").asText()).isEqualTo("CANCEL_PENDING_L1");
        ok(action(id, 20, "approve", "cancel-one", Map.of()), 200);
        assertThat(WRITES.stream().filter(w -> w.contains(":release"))).isEmpty();
        var cancelled = ok(action(id, 21, "approve", "cancel-two", Map.of()), 200);
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(WRITES.stream().filter(w -> w.contains(":release")).count()).isEqualTo(1);
        var payload = JSON.readTree(jdbc.queryForObject("SELECT payload::text FROM m2_writeback_outbox WHERE action='RELEASE_ROOM'",
                String.class));
        assertThat(payload.size()).isEqualTo(3);
        assertThat(payload.has("requestedBy")).isFalse();
        assertThat(payload.path("source").asText()).isEqualTo("M2_APPROVAL");
        assertThat(payload.path("sourceRef").asText()).isEqualTo("" + id);
    }
    @Test void req_m2_007_cancellationRejectedOrExpiredRetainsApprovedOccupancy() throws Exception {
        rules("cancel", rule("ANY", "ANY", 1, 1, 240, 3));
        long id = submit("cancel");
        ok(action(id, 20, "approve", "one", Map.of()), 200);
        ok(action(id, 10, "cancel", "cancel", Map.of()), 200);
        assertThat(ok(action(id, 20, "reject", "no", Map.of("reason", "活动尚未结束使用")), 200).path("status").asText()).isEqualTo("APPROVED");
        ok(action(id, 10, "cancel", "cancel-again", Map.of()), 200);
        INSTANT.set(NOW.plusSeconds(180));
        error(action(id, 20, "approve", "expired", Map.of()), 409, "BOOKING_ALREADY_FINALIZED");
        assertThat(detail(id).path("status").asText()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action='CANCEL_EXPIRED'", Integer.class)).isEqualTo(1);
        assertThat(WRITES.stream().filter(w -> w.contains(":release"))).isEmpty();
    }
}
