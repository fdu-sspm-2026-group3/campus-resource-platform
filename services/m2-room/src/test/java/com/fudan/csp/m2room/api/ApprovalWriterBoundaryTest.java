package com.fudan.csp.m2room.api;

import com.fudan.csp.m2room.application.BookingApprovalWriter;
import com.fudan.csp.m2room.application.BookingFailure;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import static org.assertj.core.api.Assertions.*;

/** HTTP-created bookings; the real transactional writer and PostgreSQL retain every guard. */
class ApprovalWriterBoundaryTest extends CompleteWorkflowFixture {
    private static final String TRACE = "11111111-1111-4111-8111-111111111111";
    private static final String HASH = "a".repeat(64), OTHER_HASH = "b".repeat(64);
    @Autowired BookingApprovalWriter writer;
    @Autowired BookingWorkflowRepository repository;
    private record Read(String query, String authorization, String caller, String trace) {}
    private final List<Read> reads = new CopyOnWriteArrayList<>();
    private volatile boolean bookable = true;

    @BeforeEach void observeM1HttpReads() {
        EXTERNAL.removeContext("/m1/availability-check");
        EXTERNAL.createContext("/m1/availability-check", e -> {
            reads.add(new Read(java.net.URLDecoder.decode(e.getRequestURI().getRawQuery(),
                    java.nio.charset.StandardCharsets.UTF_8), e.getRequestHeaders().getFirst("Authorization"),
                    e.getRequestHeaders().getFirst("X-Caller-Service"), e.getRequestHeaders().getFirst("X-Request-Id")));
            respond(e, 200, Map.of("roomId", 7, "bookable", bookable, "conflicts", List.of(),
                    "totalSeats", 2, "occupiedSeats", 0));
        });
    }

    @AfterEach void restoreM1HttpFixture() {
        EXTERNAL.removeContext("/m1/availability-check");
        EXTERNAL.createContext("/m1/availability-check", e -> respond(e, 200, Map.of("roomId", 7,
                "bookable", true, "conflicts", List.of(), "totalSeats", 2, "occupiedSeats", 0)));
    }

    @Test void req_m2_003_shortOverloadPersistsRejectionAndReplaysWithoutAnotherEvent() throws Exception {
        long id = submit("short-reject-submit");
        var first = writer.apply(id, 20, "reject", "short-reject", HASH, "不符合用途", TRACE);
        assertThat(first).isNotNull();
        assertThat(first.created()).isTrue();
        assertThat(first.receipt().status()).isEqualTo(200);
        assertThat(first.receipt().finalized()).isTrue();
        assertThat(first.receipt().body().path("status").asText()).isEqualTo("REJECTED");
        assertThat(first.outboxId()).isNull();
        assertActions(id, "SUBMITTED", "REJECTED");
        var before = snapshot(id);
        var replay = writer.apply(id, 20, "reject", "short-reject", HASH, "不符合用途", TRACE);
        assertThat(replay.created()).isFalse();
        assertReceipt(replay.receipt(), first.receipt());
        assertThat(snapshot(id)).isEqualTo(before);
        failure(() -> writer.apply(id, 20, "reject", "short-reject", OTHER_HASH, "不同理由", TRACE),
                409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(snapshot(id)).isEqualTo(before);
    }

    @Test void req_m2_003_targetOverloadRecordsTransferAndTakeoverAsDifferentActions() throws Exception {
        long id = submit("target-submit");
        var transfer = writer.apply(id, 20, "transfer", "transfer", HASH, "转交", 22L, TRACE);
        assertThat(transfer).isNotNull();
        assertThat(transfer.receipt().status()).isEqualTo(200);
        assertThat(transfer.receipt().body().path("approvalChain").get(0).path("assignedApproverId").asLong())
                .isEqualTo(22);
        var takeover = writer.apply(id, 99, "takeover", "takeover", HASH, "接管", 23L, TRACE);
        assertThat(takeover).isNotNull();
        assertThat(takeover.receipt().body().path("approvalChain").get(0).path("assignedApproverId").asLong())
                .isEqualTo(23);
        assertActions(id, "SUBMITTED", "TRANSFERRED", "TAKEN_OVER");
        assertThat(jdbc.queryForObject("SELECT details->>'fromApproverId' FROM approval_record"
                + " WHERE booking_id=? AND action='TAKEN_OVER'", String.class, id)).isEqualTo("22");
        assertThat(jdbc.queryForObject("SELECT details->>'toApproverId' FROM approval_record"
                + " WHERE booking_id=? AND action='TAKEN_OVER'", String.class, id)).isEqualTo("23");
    }

    @Test void req_m2_007_nonApplicantCannotStartCancellationOfApprovedBooking() throws Exception {
        long id = submit("owner-cancel-submit");
        ok(action(id, 20, "approve", "owner-approve", Map.of()), 200);
        assertThat(detail(id).path("status").asText()).isEqualTo("APPROVED");
        var before = snapshot(id);
        failure(() -> writer.apply(id, 20, "cancel", "outsider-cancel", HASH, null, TRACE),
                403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(snapshot(id)).isEqualTo(before);
    }

    @Test void req_m2_003_historicReceiptDoesNotBypassCurrentMembershipForCheckOrApply() throws Exception {
        long id = submit("receipt-owner-submit");
        // A persisted receipt is not an authorization grant. Model a historical actor no longer in the chain.
        repository.saveReceipt(30, id, "approve", "historic", HASH, 200,
                repository.projection(id), true, NOW);
        var before = snapshot(id);
        failure(() -> writer.approvalCheck(id, 30, "historic", HASH), 403, "NOT_CURRENT_APPROVER");
        failure(() -> writer.apply(id, 30, "approve", "historic", HASH, null, TRACE),
                403, "NOT_CURRENT_APPROVER");
        assertThat(snapshot(id)).isEqualTo(before);
    }

    @Test void req_m2_003_laterApproverCannotFinishCurrentNodeOrCreateReceipt() throws Exception {
        rules("pending-rules", rule("ANY", "ANY", 1, 1, 240, 30, 30));
        long id = submit("pending-submit");
        var before = snapshot(id);
        failure(() -> writer.apply(id, 21, "reject", "wrong-node", HASH, "尝试越级驳回", TRACE),
                403, "NOT_CURRENT_APPROVER");
        assertThat(snapshot(id)).isEqualTo(before);
        failure(() -> writer.approvalCheck(id, 21, "wrong-check", HASH), 403, "NOT_CURRENT_APPROVER");
        assertThat(snapshot(id)).isEqualTo(before);
    }

    @Test void req_m2_005_exactDeadlinePersistsFinalized409AndReplayWithoutRepeatingExpiration() throws Exception {
        rules("expire-rules", rule("ANY", "ANY", 1, 1, 240, 5));
        long id = submit("expire-submit");
        INSTANT.set(NOW.plusSeconds(300));
        var first = writer.apply(id, 20, "approve", "expire-approve", HASH, null, TRACE);
        assertThat(first).isNotNull();
        assertThat(first.created()).isTrue();
        assertThat(first.receipt().status()).isEqualTo(409);
        assertThat(first.receipt().finalized()).isTrue();
        assertThat(first.receipt().body().path("code").asText()).isEqualTo("BOOKING_ALREADY_FINALIZED");
        assertThat(first.outboxId()).isNull();
        assertThat(detail(id).path("status").asText()).isEqualTo("EXPIRED");
        assertActions(id, "SUBMITTED", "EXPIRED");
        var before = snapshot(id);
        var replay = writer.apply(id, 20, "approve", "expire-approve", HASH, null, TRACE);
        assertThat(replay.created()).isFalse();
        assertReceipt(replay.receipt(), first.receipt());
        assertThat(snapshot(id)).isEqualTo(before);
    }

    @Test void req_m2_006_approvalCheckReturnsExactSlotOnlyForLastLiveApprovalNode() throws Exception {
        long last = submit("check-last");
        assertThat(writer.approvalCheck(last, 20, "last-check", HASH))
                .isEqualTo(new BookingApprovalWriter.ApprovalCheck(7,
                        Instant.parse("2026-11-26T01:00:00Z"), Instant.parse("2026-11-26T02:00:00Z")));
        rules("check-rules", rule("ANY", "ANY", 1, 1, 240, 5, 5));
        long intermediate = submit("check-intermediate");
        assertThat(writer.approvalCheck(intermediate, 20, "mid-check", HASH)).isNull();
        ok(action(intermediate, 20, "approve", "mid-approve", Map.of()), 200);
        INSTANT.set(NOW.plusSeconds(300));
        assertThat(writer.approvalCheck(intermediate, 21, "due-check", HASH)).isNull();
    }

    @Test void req_m2_006_httpLastApprovalRechecksExactSlotWithServiceIdentityAndReplayDoesNotRecheck() throws Exception {
        long id = submit("http-check-submit");
        reads.clear();
        var before = snapshot(id);
        bookable = false;
        error(action(id, 20, "approve", "http-last", Map.of()), 409, "ROOM_TIME_CONFLICT");
        assertThat(snapshot(id)).isEqualTo(before);
        assertThat(reads).hasSize(1);
        assertThat(reads.get(0).query()).isEqualTo("roomId=7&from=2026-11-26T01:00:00Z&to=2026-11-26T02:00:00Z");
        assertThat(reads.get(0).authorization()).isEqualTo("Bearer test-m2-service");
        assertThat(reads.get(0).caller()).isEqualTo("m2-room");
        assertThat(reads.get(0).trace()).matches("[0-9a-f-]{36}");
        bookable = true;
        var approved = ok(action(id, 20, "approve", "http-last", Map.of()), 200);
        assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
        assertThat(reads).hasSize(2);
        var saved = snapshot(id);
        var writes = List.copyOf(WRITES);
        bookable = false;
        assertThat(ok(action(id, 20, "approve", "http-last", Map.of()), 200)).isEqualTo(approved);
        assertThat(snapshot(id)).isEqualTo(saved);
        assertThat(reads).hasSize(2);
        assertThat(WRITES).isEqualTo(writes);
    }

    @Test void req_m2_007_httpIntermediateAndCancellationApprovalsSkipM1RecheckButRecordEachAction() throws Exception {
        rules("http-two-rules", rule("ANY", "ANY", 1, 1, 240, 30, 30));
        long id = submit("http-two-submit");
        reads.clear();
        ok(action(id, 20, "approve", "http-two-l1", Map.of()), 200);
        assertThat(reads).isEmpty();
        ok(action(id, 21, "approve", "http-two-l2", Map.of()), 200);
        assertThat(reads).hasSize(1);
        var request = ok(action(id, 10, "cancel", "http-cancel", Map.of()), 200);
        assertThat(request.path("status").asText()).isEqualTo("CANCEL_PENDING_L1");
        reads.clear();
        bookable = false;
        assertThat(writer.approvalCheck(id, 20, "cancel-check", HASH)).isNull();
        ok(action(id, 20, "approve", "cancel-l1", Map.of()), 200);
        ok(action(id, 21, "approve", "cancel-l2", Map.of()), 200);
        assertThat(reads).isEmpty();
        assertThat(detail(id).path("status").asText()).isEqualTo("CANCELLED");
        assertActions(id, "SUBMITTED", "APPROVED", "APPROVED", "SYNC_CONFIRMED",
                "CANCEL_REQUESTED", "CANCEL_APPROVED", "CANCEL_APPROVED");
        assertThat(jdbc.queryForList("SELECT action FROM m2_writeback_outbox WHERE booking_id=? ORDER BY id",
                String.class, id)).containsExactly("CLAIM_ROOM", "RELEASE_ROOM");
        assertThat(WRITES.stream().filter(s -> s.contains(":release:")).count()).isEqualTo(1);
        assertEvents(id, "CANCEL_REQUESTED", "CANCEL_PENDING_L1");
        assertEvents(id, "CANCEL_APPROVED", "CANCELLED");
        var saved = snapshot(id);
        assertThat(ok(action(id, 10, "cancel", "http-cancel", Map.of()), 200)).isEqualTo(request);
        assertThat(snapshot(id)).isEqualTo(saved);
        error(v1(id, 10, "cancel", "http-cancel", Map.of()), 409, "BOOKING_ALREADY_FINALIZED");
        assertThat(snapshot(id)).isEqualTo(saved);
    }

    @Test void req_m2_007_cancellationRejectionKeepsClaimAndOldReceiptCannotBeReplayedThroughV1() throws Exception {
        long id = submit("cancel-reject-submit");
        ok(action(id, 20, "approve", "cancel-reject-approve", Map.of()), 200);
        var started = ok(action(id, 10, "cancel", "cancel-reject-start", Map.of()), 200);
        var before = snapshot(id);
        error(v1(id, 20, "reject", "v1-cancel-reject", Map.of("reason", "旧入口不能审批撤销")), 409, "BOOKING_ALREADY_FINALIZED");
        assertThat(snapshot(id)).isEqualTo(before);
        var rejected = ok(action(id, 20, "reject", "v2-cancel-reject", Map.of("reason", "保留原先教室使用")), 200);
        assertThat(rejected.path("status").asText()).isEqualTo("APPROVED");
        assertThat(rejected.path("cancellationChain").get(0).path("status").asText()).isEqualTo("REJECTED");
        assertActions(id, "SUBMITTED", "APPROVED", "SYNC_CONFIRMED", "CANCEL_REQUESTED", "CANCEL_REJECTED");
        assertEvents(id, "CANCEL_REJECTED", "APPROVED");
        assertThat(WRITES.stream().filter(s -> s.contains(":release:")).count()).isZero();
        var saved = snapshot(id);
        assertThat(ok(action(id, 10, "cancel", "cancel-reject-start", Map.of()), 200)).isEqualTo(started);
        error(v1(id, 10, "cancel", "cancel-reject-start", Map.of()), 409, "BOOKING_ALREADY_FINALIZED");
        error(v1(id, 20, "reject", "v2-cancel-reject", Map.of("reason", "保留原先教室使用")), 409, "BOOKING_ALREADY_FINALIZED");
        assertThat(snapshot(id)).isEqualTo(saved);
    }

    @Test void req_m2_007_v1PendingCancelRemainsAllowedAndPendingClaimCancelIsRejectedWithoutReceipt() throws Exception {
        long pending = submit("v1-pending");
        var cancelled = ok(v1(pending, 10, "cancel", "v1-pending-cancel", Map.of()), 200);
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.has("cancellationChain")).isFalse();
        var saved = snapshot(pending);
        assertThat(ok(v1(pending, 10, "cancel", "v1-pending-cancel", Map.of()), 200)).isEqualTo(cancelled);
        assertThat(snapshot(pending)).isEqualTo(saved);
        long syncing = submit("v1-syncing");
        claimStatus = 503;
        ok(action(syncing, 20, "approve", "v1-syncing-approve", Map.of()), 202);
        assertThat(detail(syncing).path("status").asText()).isEqualTo("APPROVAL_PENDING_SYNC");
        saved = snapshot(syncing);
        error(v1(syncing, 10, "cancel", "v1-syncing-cancel", Map.of()), 409, "BOOKING_ALREADY_FINALIZED");
        failure(() -> writer.apply(syncing, 10, "cancel", "legacy-writer", HASH, null, null, TRACE, true),
                409, "BOOKING_ALREADY_FINALIZED");
        assertThat(snapshot(syncing)).isEqualTo(saved);
    }

    @Test void req_m2_003_httpPermissionDenialStillPrecedesWriterReplayAndDownstreamCalls() throws Exception {
        long id = submit("deny-replay-submit");
        var receipt = ok(action(id, 20, "reject", "deny-replay", Map.of("reason", "教室用途不符合要求")), 200);
        assertThat(receipt.path("status").asText()).isEqualTo("REJECTED");
        var before = snapshot(id);
        var writes = List.copyOf(WRITES);
        reads.clear();
        denyPermission = "ROOM_BOOKING_APPROVE";
        error(action(id, 20, "reject", "deny-replay", Map.of("reason", "教室用途不符合要求")),
                403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(snapshot(id)).isEqualTo(before);
        assertThat(reads).isEmpty();
        assertThat(WRITES).isEqualTo(writes);
    }

    private ResponseEntity<String> v1(long id, long actor, String operation, String key, Object body) throws Exception {
        var headers = new HttpHeaders(); headers.setBearerAuth(token(actor));
        headers.setContentType(MediaType.APPLICATION_JSON); headers.set("Idempotency-Key", key);
        return http.exchange("/api/m2/v1/room-bookings/" + id + ":" + operation,
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private void assertEvents(long id, String action, String status) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE booking_id=? AND channel='AUDIT'"
                + " AND payload->>'action'=? AND payload->'after'->>'status'=?", Integer.class, id,
                "ROOM_BOOKING_" + action, status)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE booking_id=? AND channel='NOTIFY'"
                + " AND payload->'variables'->>'action'=? AND payload->'variables'->>'status'=?"
                + " AND payload->'recipients'->0->>'userId'='10'", Integer.class, id, action, status)).isEqualTo(1);
    }

    private void assertActions(long id, String... actions) {
        assertThat(jdbc.queryForList("SELECT action FROM approval_record WHERE booking_id=? ORDER BY id",
                String.class, id)).containsExactly(actions);
    }

    private void assertReceipt(BookingWorkflowRepository.OperationReceipt replay,
            BookingWorkflowRepository.OperationReceipt first) throws Exception {
        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(replay.hash()).isEqualTo(first.hash());
        assertThat(replay.status()).isEqualTo(first.status());
        assertThat(replay.finalized()).isEqualTo(first.finalized());
        // PostgreSQL jsonb decodes numbers anew; compare the same JSON representation, not Java number types.
        assertThat(replay.body()).isEqualTo(JSON.readTree(first.body().toString()));
    }

    private List<?> snapshot(long id) {
        return List.of(repository.projection(id),
                jdbc.queryForList("SELECT * FROM approval_record WHERE booking_id=? ORDER BY id", id),
                jdbc.queryForList("SELECT * FROM booking_operation_receipt WHERE booking_id=? ORDER BY id", id),
                jdbc.queryForList("SELECT * FROM m2_event_outbox WHERE booking_id=? ORDER BY id", id),
                jdbc.queryForList("SELECT * FROM m2_writeback_outbox WHERE booking_id=? ORDER BY id", id));
    }

    private void failure(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, int status, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BookingFailure.class, e -> {
            assertThat(e.status()).isEqualTo(status);
            assertThat(e.code()).isEqualTo(code);
        });
    }
}
