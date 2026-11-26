package com.fudan.csp.m3ticket.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
public class TicketAuditService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public TicketAuditService(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }

    public void transition(long ticketId, String action, Instant now) {
        var row = jdbc.queryForMap("SELECT id,operator_id,from_status,to_status,occurred_at FROM ticket_transitions"
                + " WHERE ticket_id=? AND action=? ORDER BY id DESC LIMIT 1", ticketId, action);
        String event = "m3-ticket:transition:" + row.get("id");
        Long actor = row.get("operator_id") == null ? null : ((Number) row.get("operator_id")).longValue();
        Map<String, Object> before = row.get("from_status") == null ? Map.of() : Map.of("status", row.get("from_status"));
        Instant occurredAt = ((java.sql.Timestamp) row.get("occurred_at")).toInstant();
        enqueue(event, actor, "TICKET_" + action, "TICKET", String.valueOf(ticketId), before,
                Map.of("status", row.get("to_status")), occurredAt, now);
    }
    public void rating(long ratingId, long ticketId, long actor, int score, Instant now) {
        Instant occurredAt = jdbc.queryForObject("SELECT created_at FROM ticket_ratings WHERE id=? AND ticket_id=?",
                OffsetDateTime.class, ratingId, ticketId).toInstant();
        enqueue("m3-ticket:rating:" + ratingId, actor, "TICKET_RATED", "TICKET", String.valueOf(ticketId),
                Map.of(), Map.of("score", score), occurredAt, now);
    }
    public void management(long receiptId, long actor, String action, String resource, String resourceId,
            Map<String, Object> after, Instant now) {
        enqueue("m3-ticket:management:" + receiptId, actor, action, resource, resourceId, Map.of(), after, now, now);
    }
    private void enqueue(String event, Long actor, String action, String resource, String resourceId,
            Map<String, Object> before, Map<String, Object> after, Instant occurredAt, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("审计必须与业务在同一事务");
        }
        String trace = UUID.nameUUIDFromBytes(event.getBytes(StandardCharsets.UTF_8)).toString();
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request) {
            Object original = request.getRequest().getAttribute("traceId");
            if (original instanceof String id) trace = id;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", event); payload.put("service", "m3-ticket");
        payload.put("actorId", actor); payload.put("actorType", actor == null ? "SYSTEM" : "USER");
        payload.put("action", action); payload.put("resourceType", resource); payload.put("resourceId", resourceId);
        payload.put("before", before); payload.put("after", after);
        payload.put("occurredAt", occurredAt.atOffset(ZoneOffset.UTC).toString()); payload.put("requestId", trace);
        String encoded;
        try {
            // actorId is required even for SYSTEM events; the general NON_NULL policy cannot omit it.
            ObjectNode snapshot = json.valueToTree(payload);
            if (actor == null) snapshot.putNull("actorId");
            encoded = json.writeValueAsString(snapshot);
        }
        catch (Exception invalid) { throw new IllegalStateException("审计快照无法序列化", invalid); }
        jdbc.update("INSERT INTO m3_audit_outbox(event_id,payload,next_retry_at,created_at,updated_at)"
                        + " VALUES (?,?::jsonb,?,?,?) ON CONFLICT(event_id) DO NOTHING",
                event, encoded, now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC));
    }
}
