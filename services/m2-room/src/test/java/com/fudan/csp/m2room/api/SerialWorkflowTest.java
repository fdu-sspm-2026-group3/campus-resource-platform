package com.fudan.csp.m2room.api;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.fudan.csp.m2room.application.WorkflowNodes;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;

class SerialWorkflowTest extends CompleteWorkflowFixture {
    @org.junit.jupiter.api.Test void req_m2_001_v2SubmitChecksCurrentPermissionBeforeAnyWrite() throws Exception {
        denyPermission="ROOM_BOOKING_SUBMIT";
        error(call("/room-bookings", org.springframework.http.HttpMethod.POST, 10, "denied-v2",
                java.util.Map.of("roomId",7,"date","2026-11-26","timeFrom","2026-11-26T09:00:00+08:00",
                        "timeTo","2026-11-26T10:00:00+08:00","purpose","课程讨论","expectedAttendees",2,
                        "contactPhone","00000000000")),403,"FORBIDDEN_MISSING_PERMISSION");
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject("SELECT count(*) FROM room_booking",Long.class)).isZero();
    }
    @Autowired WorkflowNodes nodes;
    @Autowired BookingWorkflowRepository bookings;
    @Autowired PlatformTransactionManager manager;

    @Test void req_m2_005_lockedExpiryReturnsBoundaryResultAndPreservesTransferredSnapshot() throws Exception {
        rules("direct-expiry", rule("ANY", "ANY", 1, 1, 240, 1, 7));
        long id = submit("direct-expiry");
        ok(action(id, 20, "transfer", "move-expiry", Map.of("approverId", 30, "reason", "转交后保留截止")), 200);
        var before = detail(id).path("approvalChain").deepCopy();
        int recordCount = jdbc.queryForObject("SELECT count(*) FROM approval_record", Integer.class);
        int eventCount = jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox", Integer.class);
        var tx = new TransactionTemplate(manager);
        Boolean notDue = tx.execute(s -> nodes.expireLocked(bookings.lock(id), NOW.plusSeconds(59)));
        assertThat(notDue).isFalse();
        assertThat(detail(id).path("approvalChain")).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record", Integer.class)).isEqualTo(recordCount);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox", Integer.class)).isEqualTo(eventCount);
        Boolean expired = tx.execute(s -> nodes.expireLocked(bookings.lock(id), NOW.plusSeconds(60)));
        assertThat(expired).isTrue();
        assertExpiredWithEvents(id, 60);
        var chain = detail(id).path("approvalChain");
        for (int i = 0; i < 2; i++) {
            for (String field : List.of("approverId", "assignedApproverId", "timeoutMinutes", "deadlineAt")) {
                assertThat(chain.get(i).path(field)).as("level %s %s", i + 1, field)
                        .isEqualTo(before.get(i).path(field));
            }
        }
        assertThat(chain.get(0).path("approverId").asLong()).isEqualTo(20);
        assertThat(chain.get(0).path("assignedApproverId").asLong()).isEqualTo(30);
        assertThat(chain.get(1).path("timeoutMinutes").asInt()).isEqualTo(7);
        Boolean finalized = tx.execute(s -> nodes.expireLocked(bookings.lock(id), NOW.plusSeconds(60)));
        assertThat(finalized).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record", Integer.class)).isEqualTo(recordCount + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox", Integer.class)).isEqualTo(eventCount + 2);
    }

    @Test void req_m2_005_expirySkipsLockedAndFutureBookingsThenPersistsEachTransitionExactlyOnce() throws Exception {
        rules("due-chain", rule("ANY", "ANY", 1, 1, 240, 1, 2));
        long locked = submit("locked"), due = submit("due");
        rules("future-chain", rule("ANY", "ANY", 1, 1, 240, 3, 4));
        long future = submit("future");
        INSTANT.set(NOW.plusSeconds(60));
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("SELECT id FROM room_booking WHERE id=? FOR UPDATE")) {
                statement.setLong(1, locked);
                try (var row = statement.executeQuery()) { assertThat(row.next()).isTrue(); }
                assertThat(nodes.expireDue()).isEqualTo(1);
                assertExpiredWithEvents(due, 60);
                assertThat(detail(locked).path("status").asText()).isEqualTo("PENDING_L1");
                assertThat(detail(future).path("status").asText()).isEqualTo("PENDING_L1");
                assertThat(nodes.expireDue()).isZero();
            } finally { connection.rollback(); }
        }
        nodes.expire(locked);
        assertExpiredWithEvents(locked, 60);
        assertThat(nodes.expireDue()).isZero();
        INSTANT.set(NOW.plusSeconds(180));
        assertThat(nodes.expireDue()).isEqualTo(1);
        assertExpiredWithEvents(future, 180);
        assertThat(nodes.expireDue()).isZero();
        nodes.expire(due);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action='EXPIRED'", Integer.class))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_writeback_outbox", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_submission_receipt", Integer.class)).isEqualTo(3);
        assertThat(WRITES).isEmpty();
    }

    private void assertExpiredWithEvents(long id, long seconds) throws Exception {
        var booking = detail(id);
        assertThat(booking.path("status").asText()).isEqualTo("EXPIRED");
        assertThat(booking.hasNonNull("currentLevel")).isFalse();
        assertThat(booking.path("approvalChain").get(0).path("status").asText()).isEqualTo("EXPIRED");
        assertThat(booking.path("approvalChain").get(1).path("status").asText()).isEqualTo("CANCELLED");
        assertThat(booking.path("approvalChain").get(1).hasNonNull("deadlineAt")).isFalse();
        var records = jdbc.queryForList("SELECT id FROM approval_record WHERE booking_id=? AND action='EXPIRED'",
                Long.class, id);
        assertThat(records).hasSize(1);
        String key = "m2-room:record:" + records.get(0);
        var events = jdbc.queryForList("SELECT channel,event_key,payload::text AS body FROM m2_event_outbox"
                + " WHERE booking_id=? AND (event_key=? OR event_key=?) ORDER BY channel",
                id, key, key + ":user:10");
        assertThat(events).hasSize(2);
        assertThat(events.stream().map(e -> e.get("channel"))).containsExactly("AUDIT", "NOTIFY");
        var audit = JSON.readTree(events.get(0).get("body").toString());
        assertThat(audit.path("eventId").asText()).isEqualTo(key);
        assertThat(audit.path("actorType").asText()).isEqualTo("SYSTEM");
        assertThat(audit.path("actorId").isNull()).isTrue();
        assertThat(audit.path("action").asText()).isEqualTo("ROOM_BOOKING_EXPIRED");
        assertThat(audit.path("before").path("status").asText()).isEqualTo("PENDING_L1");
        assertThat(audit.path("after").path("status").asText()).isEqualTo("EXPIRED");
        assertThat(audit.path("occurredAt").asText()).isEqualTo(NOW.plusSeconds(seconds).toString());
        assertThat(UUID.fromString(audit.path("requestId").asText()).toString()).isEqualTo(audit.path("requestId").asText());
        var notify = JSON.readTree(events.get(1).get("body").toString());
        assertThat(notify.path("bizKey").asText()).isEqualTo(key + ":user:10");
        assertThat(notify.path("templateCode").asText()).isEqualTo("M2_WORKFLOW_EVENT");
        assertThat(notify.path("recipients").get(0).path("userId").asLong()).isEqualTo(10);
        assertThat(notify.path("variables").path("status").asText()).isEqualTo("EXPIRED");
    }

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
