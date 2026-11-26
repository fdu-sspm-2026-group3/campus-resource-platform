package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.InvalidArgumentException;
import com.fudan.csp.m3ticket.domain.ManagementException;
import com.fudan.csp.m3ticket.infrastructure.M3ManagementRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeadRecoveryService {
    private final JdbcTemplate jdbc;
    private final M3ManagementRepository receipts;
    private final TicketWorkflowRepository tickets;
    private final TicketAuditService audit;
    private final RequestFingerprint fingerprints;
    private final Clock clock;
    public DeadRecoveryService(JdbcTemplate jdbc, M3ManagementRepository receipts, TicketWorkflowRepository tickets,
            TicketAuditService audit, RequestFingerprint fingerprints, Clock clock) {
        this.jdbc = jdbc; this.receipts = receipts; this.tickets = tickets;
        this.audit = audit; this.fingerprints = fingerprints; this.clock = clock;
    }
    public record RecoveryReceipt(long outboxId, String status, Instant recoveredAt, boolean alreadyProcessed) {}

    @Transactional
    public RecoveryReceipt recover(boolean auditQueue, long id, long actor, String reason, String key) {
        String note = reason == null ? "" : reason.trim();
        if (id < 1 || note.length() < 5 || note.length() > 500) throw new InvalidArgumentException("恢复原因需要5至500字");
        String queue = auditQueue ? "AUDIT" : "BUSINESS";
        String fingerprint = fingerprints.of(receipts.encode(Map.of("queue", queue, "id", id, "reason", note)));
        receipts.lockActor(actor);
        var replay = receipts.receipt(actor, key, fingerprint);
        if (replay.isPresent()) {
            var stored = receipts.decode(replay.get().response(), RecoveryReceipt.class);
            return new RecoveryReceipt(stored.outboxId(), stored.status(), stored.recoveredAt(), true);
        }
        String table = auditQueue ? "m3_audit_outbox" : "m3_outbox";
        // Match the workflow writer's ticket -> outbox lock order.
        if (!auditQueue) {
            var owners = jdbc.queryForList("SELECT ticket_id FROM m3_outbox WHERE id=?", Long.class, id);
            if (owners.isEmpty()) missing();
            tickets.lockById(owners.get(0)).orElseThrow(() -> new ManagementException(ErrorCode.RESOURCE_NOT_FOUND, 404, "工单不存在"));
        }
        var rows = jdbc.queryForList("SELECT * FROM " + table + " WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) missing();
        var row = rows.get(0);
        if (!"DEAD".equals(row.get("status"))) conflict("只允许恢复 DEAD 记录");
        if (!auditQueue) validateCause(row);
        Instant now = clock.instant();
        String generation = auditQueue ? "generation=generation+1,attempts=0"
                : "attempts=attempts+1,retry_base=attempts+1";
        jdbc.update("UPDATE " + table + " SET status='PENDING'," + generation
                + ",next_retry_at=?,updated_at=? WHERE id=?", now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC), id);
        jdbc.update("INSERT INTO m3_recovery_log(queue,outbox_id,operator_id,reason,occurred_at) VALUES (?,?,?,?,?)",
                queue, id, actor, note, now.atOffset(ZoneOffset.UTC));
        var response = new RecoveryReceipt(id, "PENDING", now, false);
        long receipt = receipts.saveReceipt(actor, key, fingerprint, response, now);
        audit.management(receipt, actor, "DEAD_RECOVERED", queue + "_OUTBOX", String.valueOf(id),
                Map.of("status", "PENDING"), now);
        return response;
    }
    private void validateCause(Map<String, Object> row) {
        String action = (String) row.get("action");
        long ticket = ((Number) row.get("ticket_id")).longValue();
        if ("BLOCK_ROOM".equals(action)) {
            if (!hasTransition(ticket, "'START'")) conflict("下架缺少原开工因果");
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM m3_outbox WHERE ticket_id=?"
                    + " AND action='RELEASE_ROOM' AND status='SENT')", Boolean.class, ticket))) conflict("恢复已确认，不能再次下架");
        } else if ("RELEASE_ROOM".equals(action)) {
            if (!hasTransition(ticket, "'ACCEPT','CANCEL'") || !hasTransition(ticket, "'START'")) conflict("恢复缺少验收或取消及原下架因果");
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM m3_outbox WHERE ticket_id=?"
                    + " AND action='BLOCK_ROOM')", Boolean.class, ticket))) conflict("缺少原下架记录");
        }
        if (row.get("payload") == null) conflict("历史记录缺少原请求快照，需要核对，不能重建或编辑");
    }
    private boolean hasTransition(long id, String actions) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM ticket_transitions WHERE ticket_id=?"
                + " AND action IN (" + actions + "))", Boolean.class, id));
    }
    private static void missing() { throw new ManagementException(ErrorCode.RESOURCE_NOT_FOUND, 404, "待发记录不存在"); }
    private static void conflict(String message) { throw new ManagementException(ErrorCode.CONFLICT, 409, message); }
}
