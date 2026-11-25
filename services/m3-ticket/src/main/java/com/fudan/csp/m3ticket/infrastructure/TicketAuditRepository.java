package com.fudan.csp.m3ticket.infrastructure;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class TicketAuditRepository {
    private final JdbcTemplate jdbc;
    public TicketAuditRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public record Row(long id, String eventId, String payload, int attempts, long generation) {}
    public List<Row> claim(Instant now) {
        return jdbc.query("UPDATE m3_audit_outbox SET generation=generation+1,attempts=attempts+1,"
                        + "next_retry_at=?,updated_at=? WHERE id IN (SELECT id FROM m3_audit_outbox"
                        + " WHERE status='PENDING' AND next_retry_at<=? ORDER BY id LIMIT 20 FOR UPDATE SKIP LOCKED)"
                        + " RETURNING id,event_id,payload::text,attempts,generation",
                (rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getLong(5)),
                now.plusSeconds(120).atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC));
    }
    public void finish(Row row, boolean sent, Instant now) {
        String status = sent ? "SENT" : row.attempts() >= 8 ? "DEAD" : "PENDING";
        long delay = Math.min(3600, 5L << Math.min(row.attempts(), 10));
        jdbc.update("UPDATE m3_audit_outbox SET status=?,last_error=?,next_retry_at=?,updated_at=?"
                        + " WHERE id=? AND status='PENDING' AND generation=?",
                status, sent ? null : "集中审计未可靠接收，请核对当前服务权限及依赖",
                now.plusSeconds(delay).atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC), row.id(), row.generation());
    }
    public Map<String, Object> pending() {
        return Map.of("items", jdbc.queryForList("SELECT id,event_id AS \"eventId\",status,attempts,"
                        + "last_error AS \"lastError\" FROM m3_audit_outbox WHERE status<>'SENT' ORDER BY id LIMIT 200"),
                "total", jdbc.queryForObject("SELECT count(*) FROM m3_audit_outbox WHERE status<>'SENT'", Long.class));
    }
}
