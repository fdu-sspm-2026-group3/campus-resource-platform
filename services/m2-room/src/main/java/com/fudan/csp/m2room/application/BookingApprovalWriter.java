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

    public BookingApprovalWriter(BookingWorkflowRepository repository, BookingOutboxRepository outbox,
            JdbcTemplate jdbc, ObjectMapper json, ObjectProvider<Clock> clocks) {
        this.repository = repository; this.outbox = outbox; this.jdbc = jdbc; this.json = json;
        clock = clocks.getIfAvailable(Clock::systemUTC);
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
        var body = repository.projection(id);
        return new ApprovalCheck(body.path("roomId").asLong(), Instant.parse(body.path("timeFrom").asText()),
                Instant.parse(body.path("timeTo").asText()));
    }

    @Transactional
    public Applied apply(long id, long actor, String operation, String key, String hash, String opinion, String trace) {
        var booking = repository.lock(id);
        boolean cancel = "cancel".equals(operation);
        requireOwner(id, actor, cancel, booking);
        // Lock first, then re-read the receipt: concurrent same-key retries see the committed result.
        var existing = repository.receipt(actor, id, operation, key);
        if (existing.isPresent()) {
            if (!hash.equals(existing.get().hash())) throw BookingFailure.reused();
            return new Applied(existing.get(), outbox.forBooking(id).orElse(null), false);
        }
        requirePending(id, actor, cancel, booking);
        int level = booking.level();
        var now = clock.instant(); var at = BookingSubmissionRepository.at(now);
        String nodeStatus = cancel ? "CANCELLED" : "reject".equals(operation) ? "REJECTED" : "APPROVED";
        String target = nodeStatus;
        Integer nextLevel = null;
        if ("approve".equals(operation)) {
            var next = jdbc.queryForList("SELECT level FROM approval_node WHERE booking_id=? AND level=?"
                    + " AND status='NOT_STARTED' AND deleted_at IS NULL", Integer.class, id, level + 1);
            if (!next.isEmpty()) { nextLevel = next.get(0); target = "PENDING_L" + nextLevel; }
        }
        jdbc.update("UPDATE approval_node SET status=?,updated_at=? WHERE booking_id=? AND level=?",
                nodeStatus, at, id, level);
        if (nextLevel != null) jdbc.update("UPDATE approval_node SET status='PENDING',updated_at=?"
                + " WHERE booking_id=? AND level=?", at, id, nextLevel);
        else jdbc.update("UPDATE approval_node SET status='CANCELLED',updated_at=?"
                + " WHERE booking_id=? AND status='NOT_STARTED'", at, id);
        jdbc.update("UPDATE room_booking SET status=?,current_level=?,version=version+1,updated_at=? WHERE id=?",
                target, nextLevel, at, id);
        jdbc.update("INSERT INTO approval_record(booking_id,level,action,actor_type,actor_id,opinion,"
                        + "from_status,to_status,trace_id,occurred_at,created_at) VALUES (?, ?,?,'USER',?,?,?,?,?,?,?)",
                id, level, nodeStatus, actor, opinion, booking.status(), target, trace, at, at);
        Long outboxId = null;
        if ("APPROVED".equals(target)) {
            JsonNode bookingBody = repository.projection(id);
            var payload = json.createObjectNode();
            payload.put("roomId", bookingBody.path("roomId").asLong()); payload.put("scope", "WHOLE_ROOM");
            payload.put("source", "M2_APPROVAL"); payload.put("sourceRef", String.valueOf(id));
            payload.put("timeFrom", bookingBody.path("timeFrom").asText()); payload.put("timeTo", bookingBody.path("timeTo").asText());
            payload.put("reason", "教室申请审批通过"); payload.put("requestedBy", actor);
            outboxId = outbox.enqueue(id, "BLOCK_ROOM", payload, now);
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
        if (!booking.status().startsWith("PENDING_L")) {
            throw new BookingFailure(409, "BOOKING_ALREADY_FINALIZED", "申请已结束，不能再次处理");
        }
        if (!cancel && repository.currentApprover(id, booking.level()) != actor) {
            throw new BookingFailure(403, "NOT_CURRENT_APPROVER", "不是当前节点审批人");
        }
    }
}
