package com.fudan.csp.m2room.api;

import com.fudan.csp.m2room.application.BookingApprovalWriter;
import com.fudan.csp.m2room.application.BookingFailure;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.*;

/** HTTP-created bookings; the real transactional writer and PostgreSQL retain every guard. */
class ApprovalWriterBoundaryTest extends CompleteWorkflowFixture {
    private static final String TRACE = "11111111-1111-4111-8111-111111111111";
    private static final String HASH = "a".repeat(64), OTHER_HASH = "b".repeat(64);
    @Autowired BookingApprovalWriter writer;
    @Autowired BookingWorkflowRepository repository;

    @Test void shortOverloadPersistsRejectionAndReplaysWithoutAnotherEvent() throws Exception {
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

    @Test void targetOverloadRecordsTransferAndTakeoverAsDifferentActions() throws Exception {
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

    @Test void nonApplicantCannotStartCancellationOfApprovedBooking() throws Exception {
        long id = submit("owner-cancel-submit");
        ok(action(id, 20, "approve", "owner-approve", Map.of()), 200);
        assertThat(detail(id).path("status").asText()).isEqualTo("APPROVED");
        var before = snapshot(id);
        failure(() -> writer.apply(id, 20, "cancel", "outsider-cancel", HASH, null, TRACE),
                403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(snapshot(id)).isEqualTo(before);
    }

    @Test void historicReceiptDoesNotBypassCurrentMembershipForCheckOrApply() throws Exception {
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

    @Test void laterApproverCannotFinishCurrentNodeOrCreateReceipt() throws Exception {
        rules("pending-rules", rule("ANY", "ANY", 1, 1, 240, 30, 30));
        long id = submit("pending-submit");
        var before = snapshot(id);
        failure(() -> writer.apply(id, 21, "reject", "wrong-node", HASH, "尝试越级驳回", TRACE),
                403, "NOT_CURRENT_APPROVER");
        assertThat(snapshot(id)).isEqualTo(before);
        failure(() -> writer.approvalCheck(id, 21, "wrong-check", HASH), 403, "NOT_CURRENT_APPROVER");
        assertThat(snapshot(id)).isEqualTo(before);
    }

    @Test void exactDeadlinePersistsFinalized409AndReplayWithoutRepeatingExpiration() throws Exception {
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

    @Test void approvalCheckReturnsExactSlotOnlyForLastLiveApprovalNode() throws Exception {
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
