package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.*;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class BookingCompensations {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final IdentityAuthorizationClient identity;
    private final BookingWorkflowRepository bookings;
    private final WorkflowNodes nodes;
    private final TransactionTemplate tx;
    private final Clock clock;
    public BookingCompensations(JdbcTemplate jdbc, ObjectMapper json, IdentityAuthorizationClient identity,
            BookingWorkflowRepository bookings, WorkflowNodes nodes,
            org.springframework.transaction.PlatformTransactionManager manager, ObjectProvider<Clock> clocks) {
        this.jdbc = jdbc; this.json = json; this.identity = identity; this.bookings = bookings; this.nodes = nodes;
        this.tx = new TransactionTemplate(manager); this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }
    public JsonNode page(Jwt jwt, String trace) {
        ApprovalRulesService.require(identity.authorize(jwt, "IDENTITY_MANAGE", trace));
        var rows = jdbc.queryForList("SELECT id,booking_id AS \"bookingId\",'RESOURCE' AS kind,action,status,attempts,last_error AS \"lastError\""
                + " FROM m2_writeback_outbox WHERE status<>'SENT' AND deleted_at IS NULL"
                + " UNION ALL SELECT id,booking_id,'EVENT',channel,status,attempts,last_error"
                + " FROM m2_event_outbox WHERE status<>'SENT' AND deleted_at IS NULL ORDER BY \"bookingId\",kind,id LIMIT 200");
        return json.valueToTree(Map.of("items", rows));
    }
    public JsonNode retry(long id, Jwt jwt, String key, JsonNode body, String trace) {
        ApprovalRulesService.require(identity.authorize(jwt, "IDENTITY_MANAGE", trace));
        if (id < 1 || key == null || key.isBlank() || body == null || !body.isObject() || body.size() != 1
                || !body.path("kind").isTextual() || !Set.of("RESOURCE", "EVENT").contains(body.path("kind").asText())) throw BookingFailure.invalid();
        String kind = body.path("kind").asText(), table = "RESOURCE".equals(kind) ? "m2_writeback_outbox" : "m2_event_outbox";
        long actor = Long.parseLong(jwt.getSubject());
        return tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "compensation:" + kind + ":" + id);
            var receipt = jdbc.query("SELECT idempotency_key,response_body::text FROM m2_management_receipt WHERE actor_id=? AND resource_id=?"
                    + " AND kind=? AND booking_submission_key_digest(idempotency_key)=booking_submission_key_digest(?)",
                    (rs, i) -> {
                        if (!key.equals(rs.getString(1))) throw BookingFailure.reused();
                        return parse(rs.getString(2));
                    }, actor, id, kind, key);
            if (!receipt.isEmpty()) return receipt.get(0);
            var candidates = jdbc.queryForList("SELECT booking_id FROM " + table + " WHERE id=? AND deleted_at IS NULL", id);
            if (candidates.isEmpty()) throw new BookingFailure(404, "RESOURCE_NOT_FOUND", "补偿不存在");
            long booking = ((Number) candidates.get(0).get("booking_id")).longValue();
            var b = bookings.lock(booking);
            var row = jdbc.queryForMap("SELECT * FROM " + table + " WHERE id=? FOR UPDATE", id);
            if (!"DEAD".equals(row.get("status"))) throw new BookingFailure(409, "CONFLICT", "仅DEAD可人工重试");
            if ("RESOURCE".equals(kind)) requireCause(b, row.get("action").toString());
            var now = clock.instant(); var at = BookingSubmissionRepository.at(now);
            jdbc.update("UPDATE " + table + " SET status='PENDING',attempts=0,last_error=NULL,next_retry_at=?,updated_at=?,lease_version=lease_version+1 WHERE id=?",
                    at, at, id);
            nodes.record(b, "COMPENSATION_RETRIED", actor, null, b.status(), trace,
                    json.valueToTree(Map.of("kind", kind, "outboxId", id)), now);
            var response = json.valueToTree(Map.of("id", id, "kind", kind, "status", "PENDING"));
            jdbc.update("INSERT INTO m2_management_receipt(actor_id,resource_id,kind,idempotency_key,response_body,created_at)"
                    + " VALUES(?,?,?,?,CAST(? AS jsonb),?)", actor, id, kind, key, response.toString(), at);
            return response;
        });
    }
    public void requireCause(BookingWorkflowRepository.Booking b, String action) {
        boolean valid = "CLAIM_ROOM".equals(action) ? "APPROVAL_PENDING_SYNC".equals(b.status())
                : "BLOCK_ROOM".equals(action) ? "APPROVED".equals(b.status())
                : "CANCELLED".equals(b.status()) && Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM m2_writeback_outbox WHERE booking_id=? AND action IN ('BLOCK_ROOM','CLAIM_ROOM') AND status='SENT')",
                        Boolean.class, b.id()));
        if (!valid) throw new BookingFailure(409, "COMPENSATION_CAUSALITY_CONFLICT", "申请状态不再允许该资源动作");
    }
    private JsonNode parse(String s) {
        try { return json.readTree(s); } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid retry receipt"); }
    }
}
