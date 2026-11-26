package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.BookingOutboxRepository;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository.OperationReceipt;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class BookingApprovalWriter {
    public record Applied(OperationReceipt receipt, Long outboxId, boolean created) {}
    public record ApprovalCheck(long roomId, Instant from, Instant to) {}
    private final BookingWorkflowRepository repository;
    private final BookingOutboxRepository outbox;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final WorkflowNodes nodes;

    public BookingApprovalWriter(BookingWorkflowRepository repository, BookingOutboxRepository outbox,
            JdbcTemplate jdbc, ObjectMapper json, ObjectProvider<Clock> clocks, WorkflowNodes nodes) {
        this.repository = repository; this.outbox = outbox; this.jdbc = jdbc; this.json = json;
        clock = clocks.getIfAvailable(Clock::systemUTC);
        this.nodes = nodes;
    }

    /** Release the local lock before HTTP; apply revalidates the state and receipt after the check. */
    @Transactional
    public ApprovalCheck approvalCheck(long id, long actor, String key, String hash) {
        var booking = repository.lock(id);
        requireOwner(id, actor, false, booking);
        var existing = repository.receipt(actor, id, "approve", key);
        if (existing.isPresent()) {
            if (!hash.equals(existing.get().hash())) throw BookingFailure.reused();
            return null;
        }
        requirePending(id, actor, false, booking);
        if (nodes.cancellation(booking) || nodes.next(booking) != null || nodes.due(booking, clock.instant())) return null;
        var body = repository.projection(id);
        return new ApprovalCheck(body.path("roomId").asLong(), Instant.parse(body.path("timeFrom").asText()),
                Instant.parse(body.path("timeTo").asText()));
    }

    @Transactional
    public Applied apply(long id, long actor, String operation, String key, String hash, String opinion, String trace) {
        return apply(id, actor, operation, key, hash, opinion, null, trace);
    }

    @Transactional
    public Applied apply(long id, long actor, String operation, String key, String hash, String opinion, Long targetActor, String trace) {
        return apply(id, actor, operation, key, hash, opinion, targetActor, trace, false);
    }
    @Transactional
    public Applied apply(long id, long actor, String operation, String key, String hash, String opinion, Long targetActor, String trace, boolean legacy) {
        var booking = repository.lock(id);
        boolean cancel = "cancel".equals(operation);
        if (!"takeover".equals(operation)) requireOwner(id, actor, cancel, booking);
        // Lock first, then re-read the receipt: concurrent same-key retries see the committed result.
        var existing = repository.receipt(actor, id, operation, key);
        if (legacy && (cancel && ("APPROVED".equals(booking.status()) || nodes.cancellation(booking)
                || "APPROVAL_PENDING_SYNC".equals(booking.status()))
                || existing.isEmpty() && nodes.cancellation(booking)
                || existing.isPresent() && !existing.get().body().path("cancellationChain").isEmpty())) {
            throw new BookingFailure(409, "BOOKING_ALREADY_FINALIZED", "旧入口不处理已批准申请的撤销审批，请使用v2");
        }
        if (existing.isPresent()) {
            if (!hash.equals(existing.get().hash())) throw BookingFailure.reused();
            return new Applied(existing.get(), outbox.forBooking(id).orElse(null), false);
        }
        var now = clock.instant(); var at = BookingSubmissionRepository.at(now);
        if (nodes.expireLocked(booking, now)) {
            var response = json.valueToTree(Map.of("code", "BOOKING_ALREADY_FINALIZED", "message", "当前节点已超时", "traceId", trace));
            return new Applied(repository.saveReceipt(actor, id, operation, key, hash, 409, response, true, now), null, true);
        }
        if (cancel && "APPROVED".equals(booking.status())) {
            nodes.startCancellation(booking, now); nodes.updateBooking(booking, "CANCEL_PENDING_L1", 1, now);
            nodes.record(booking, "CANCEL_REQUESTED", actor, null, "CANCEL_PENDING_L1", trace, null, now);
            return new Applied(repository.saveReceipt(actor, id, operation, key, hash, 200, repository.projection(id), true, now), null, true);
        }
        if (cancel && nodes.cancellation(booking)) {
            throw new BookingFailure(409, "BOOKING_ALREADY_FINALIZED", "撤销审批已开始，不能绕过审批直接取消");
        }
        requirePending(id, actor, cancel || "takeover".equals(operation), booking);
        if (targetActor != null) {
            long old = nodes.current(booking).approver();
            nodes.transfer(booking, targetActor, now);
            nodes.record(booking, "takeover".equals(operation) ? "TAKEN_OVER" : "TRANSFERRED", actor, opinion,
                    booking.status(), trace, json.valueToTree(Map.of("fromApproverId", old, "toApproverId", targetActor)), now);
            return new Applied(repository.saveReceipt(actor, id, operation, key, hash, 200, repository.projection(id), true, now), null, true);
        }
        int level = booking.level();
        boolean cancellation = nodes.cancellation(booking);
        String nodeStatus = cancel ? "CANCELLED" : "reject".equals(operation) ? "REJECTED" : "APPROVED";
        String target = cancellation && "reject".equals(operation) ? "APPROVED" : nodeStatus;
        Integer nextLevel = null;
        if ("approve".equals(operation)) {
            nextLevel = nodes.next(booking);
            target = nextLevel == null ? cancellation ? "CANCELLED" : "APPROVAL_PENDING_SYNC"
                    : (cancellation ? "CANCEL_PENDING_L" : "PENDING_L") + nextLevel;
        }
        nodes.finish(booking, nodeStatus, nextLevel, now); nodes.updateBooking(booking, target, nextLevel, now);
        nodes.record(booking, cancellation ? "reject".equals(operation) ? "CANCEL_REJECTED" : "CANCEL_APPROVED" : nodeStatus,
                actor, opinion, target, trace, null, now);
        Long outboxId = null;
        if ("APPROVAL_PENDING_SYNC".equals(target) && !cancellation) {
            JsonNode bookingBody = repository.projection(id);
            var payload = json.createObjectNode();
            payload.put("roomId", bookingBody.path("roomId").asLong()); payload.put("scope", "WHOLE_ROOM");
            payload.put("source", "M2_APPROVAL"); payload.put("sourceRef", String.valueOf(id));
            payload.put("timeFrom", bookingBody.path("timeFrom").asText()); payload.put("timeTo", bookingBody.path("timeTo").asText());
            payload.put("reason", "教室申请审批通过"); payload.put("requestedBy", actor);
            outboxId = outbox.enqueue(id, "CLAIM_ROOM", payload, now);
        }
        if ("CANCELLED".equals(target) && cancellation) {
            outboxId = outbox.enqueue(id, "RELEASE_ROOM", json.valueToTree(Map.of("source", "M2_APPROVAL", "sourceRef", "" + id,
                    "reason", "撤销审批通过")), now);
        }
        JsonNode response = repository.projection(id);
        int httpStatus = outboxId == null ? 200 : 202;
        if (outboxId != null) response = json.valueToTree(Map.of("code", "DOWNSTREAM_SYNC_PENDING",
                "message", "审批已保存，座位同步待完成", "traceId", trace,
                "details", Map.of("bookingId", id, "status", target, "syncStatus", "PENDING")));
        var receipt = repository.saveReceipt(actor, id, operation, key, hash, httpStatus, response,
                outboxId == null, now);
        return new Applied(receipt, outboxId, true);
    }

    private void requireOwner(long id, long actor, boolean cancel, BookingWorkflowRepository.Booking booking) {
        if (cancel ? booking.applicant() != actor : !repository.isApprover(id, actor)) {
            throw new BookingFailure(403, cancel ? "FORBIDDEN_MISSING_PERMISSION" : "NOT_CURRENT_APPROVER",
                    cancel ? "只有申请人可以撤销申请" : "不是该申请的指定审批人");
        }
    }

    private void requirePending(long id, long actor, boolean cancel, BookingWorkflowRepository.Booking booking) {
        if (!nodes.pending(booking)) {
            throw new BookingFailure(409, "BOOKING_ALREADY_FINALIZED", "申请已结束，不能再次处理");
        }
        if (!cancel && nodes.current(booking).approver() != actor) {
            throw new BookingFailure(403, "NOT_CURRENT_APPROVER", "不是当前节点审批人");
        }
    }
}
