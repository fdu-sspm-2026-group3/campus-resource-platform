package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository;
import java.time.*;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class WorkflowNodes {
    public record Node(long approver, int timeout, Instant deadline) {}
    private final JdbcTemplate jdbc;
    private final BookingWorkflowRepository bookings;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final boolean scheduled;
    private final WorkflowEvents events;
    public WorkflowNodes(JdbcTemplate jdbc, BookingWorkflowRepository bookings, ObjectProvider<Clock> clocks,
            org.springframework.transaction.PlatformTransactionManager manager,
            @Value("${csp.room.workflow-scheduling-enabled:true}") boolean scheduled, WorkflowEvents events) {
        this.jdbc = jdbc; this.bookings = bookings; this.clock = clocks.getIfAvailable(Clock::systemUTC);
        this.tx = new TransactionTemplate(manager); this.scheduled = scheduled;
        this.events = events;
    }
    public String table(BookingWorkflowRepository.Booking b) {
        return cancellation(b) ? "cancellation_node" : "approval_node";
    }
    public boolean cancellation(BookingWorkflowRepository.Booking b) { return b.status().startsWith("CANCEL_PENDING_L"); }
    public boolean pending(BookingWorkflowRepository.Booking b) { return b.status().startsWith("PENDING_L") || cancellation(b); }
    private String where(BookingWorkflowRepository.Booking b) {
        return "booking_id=? AND deleted_at IS NULL" + (cancellation(b)
                ? " AND round=(SELECT cancellation_round FROM room_booking WHERE id=booking_id)" : "");
    }
    public Node current(BookingWorkflowRepository.Booking b) {
        return jdbc.queryForObject("SELECT COALESCE(assigned_approver_id,approver_user_id),timeout_minutes,deadline_at FROM "
                + table(b) + " WHERE " + where(b) + " AND level=? AND status='PENDING'", (rs, i) -> {
            OffsetDateTime d = rs.getObject(3, OffsetDateTime.class);
            return new Node(rs.getLong(1), rs.getInt(2), d == null ? null : d.toInstant());
        }, b.id(), b.level());
    }
    public boolean due(BookingWorkflowRepository.Booking b, Instant now) {
        if (!pending(b)) return false;
        Instant deadline = current(b).deadline();
        return deadline != null && !now.isBefore(deadline);
    }
    public Integer next(BookingWorkflowRepository.Booking b) {
        var rows = jdbc.queryForList("SELECT level FROM " + table(b) + " WHERE " + where(b)
                + " AND level=? AND status='NOT_STARTED'", Integer.class, b.id(), b.level() + 1);
        return rows.isEmpty() ? null : rows.get(0);
    }
    public void finish(BookingWorkflowRepository.Booking b, String status, Integer next, Instant now) {
        var at = BookingSubmissionRepository.at(now);
        jdbc.update("UPDATE " + table(b) + " SET status=?,updated_at=? WHERE " + where(b) + " AND level=?",
                status, at, b.id(), b.level());
        if (next != null) jdbc.update("UPDATE " + table(b)
                + " SET status='PENDING',deadline_at=? + timeout_minutes * interval '1 minute',updated_at=? WHERE "
                + where(b) + " AND level=?", at, at, b.id(), next);
        else jdbc.update("UPDATE " + table(b) + " SET status='CANCELLED',updated_at=? WHERE "
                + where(b) + " AND status='NOT_STARTED'", at, b.id());
    }
    public void transfer(BookingWorkflowRepository.Booking b, long target, Instant now) {
        jdbc.update("UPDATE " + table(b) + " SET assigned_approver_id=?,updated_at=? WHERE " + where(b) + " AND level=?",
                target, BookingSubmissionRepository.at(now), b.id(), b.level());
    }
    public void startCancellation(BookingWorkflowRepository.Booking b, Instant now) {
        var at = BookingSubmissionRepository.at(now);
        int round = jdbc.queryForObject("UPDATE room_booking SET cancellation_round=cancellation_round+1 WHERE id=? RETURNING cancellation_round",
                Integer.class, b.id());
        jdbc.update("INSERT INTO cancellation_node(booking_id,round,level,approver_user_id,assigned_approver_id,"
                + "timeout_minutes,status,deadline_at,created_at,updated_at)"
                + " SELECT booking_id,?,level,approver_user_id,approver_user_id,timeout_minutes,"
                + "CASE WHEN level=1 THEN 'PENDING' ELSE 'NOT_STARTED' END,"
                + "CASE WHEN level=1 THEN ? + timeout_minutes * interval '1 minute' ELSE NULL END,?,?"
                + " FROM approval_node WHERE booking_id=? AND deleted_at IS NULL ORDER BY level", round, at, at, at, b.id());
    }
    public void updateBooking(BookingWorkflowRepository.Booking b, String target, Integer level, Instant now) {
        jdbc.update("UPDATE room_booking SET status=?,current_level=?,version=version+1,updated_at=? WHERE id=?",
                target, level, BookingSubmissionRepository.at(now), b.id());
    }
    public void record(BookingWorkflowRepository.Booking b, String action, Long actor, String opinion,
            String target, String trace, JsonNode details, Instant now) {
        var at = BookingSubmissionRepository.at(now);
        long record = jdbc.queryForObject("INSERT INTO approval_record(booking_id,level,action,actor_type,actor_id,opinion,from_status,to_status,"
                + "trace_id,details,occurred_at,created_at) VALUES(?,?,?,?,?,?,?,?,?,CAST(? AS jsonb),?,?) RETURNING id", Long.class,
                b.id(), b.level(), action, actor == null ? "SYSTEM" : "USER", actor, opinion,
                b.status(), target, trace, details == null ? "{}" : details.toString(), at, at);
        events.record(record, now);
    }
    public boolean expireLocked(BookingWorkflowRepository.Booking b, Instant now) {
        if (!due(b, now)) return false;
        String target = cancellation(b) ? "APPROVED" : "EXPIRED";
        finish(b, "EXPIRED", null, now); updateBooking(b, target, null, now);
        record(b, cancellation(b) ? "CANCEL_EXPIRED" : "EXPIRED", null, null, target,
                java.util.UUID.randomUUID().toString(), null, now);
        return true;
    }
    public void expire(long id) { tx.executeWithoutResult(s -> expireLocked(bookings.lock(id), clock.instant())); }
    @Scheduled(fixedDelayString="${csp.room.workflow-poll-ms:30000}")
    public void tick() { if (scheduled) expireDue(); }
    public int expireDue() {
        return tx.execute(s -> {
            var ids = jdbc.queryForList("SELECT b.id FROM room_booking b WHERE b.deleted_at IS NULL"
                    + " AND (b.status LIKE 'PENDING_L%' OR b.status LIKE 'CANCEL_PENDING_L%')"
                    + " ORDER BY b.id FOR UPDATE OF b SKIP LOCKED", Long.class);
            int count = 0;
            for (long id : ids) if (expireLocked(bookings.lock(id), clock.instant())) count++;
            return count;
        });
    }
}
