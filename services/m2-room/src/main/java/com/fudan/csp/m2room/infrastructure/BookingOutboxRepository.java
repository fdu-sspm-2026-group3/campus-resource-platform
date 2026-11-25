package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class BookingOutboxRepository {
    public record Row(long id, long bookingId, String action, String key, JsonNode payload, int attempts, long lease) {}
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    public BookingOutboxRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }

    public long enqueue(long booking, String action, JsonNode payload, Instant now) {
        Long id = jdbc.queryForObject("INSERT INTO m2_writeback_outbox(booking_id,action,idempotency_key,payload,"
                        + "next_retry_at,created_at,updated_at) VALUES (:booking,:action,:key,CAST(:payload AS jsonb),:now,:now,:now)"
                        + " ON CONFLICT(booking_id,action) DO UPDATE SET id=m2_writeback_outbox.id RETURNING id",
                new MapSqlParameterSource("booking", booking).addValue("action", action)
                        .addValue("key", "M2_APPROVAL:" + booking + ":" + ("RELEASE_ROOM".equals(action) ? "release" : "block"))
                        .addValue("payload", payload.toString()).addValue("now", BookingSubmissionRepository.at(now)), Long.class);
        return id;
    }

    public Optional<Long> forBooking(long id) {
        return jdbc.queryForList("SELECT id FROM m2_writeback_outbox WHERE booking_id=:id ORDER BY id DESC LIMIT 1",
                new MapSqlParameterSource("id", id), Long.class).stream().findFirst();
    }

    public List<Row> claim(Instant now, Long firstId) {
        return jdbc.query("UPDATE m2_writeback_outbox SET lease_version=lease_version+1,next_retry_at=:lease,updated_at=:now,attempts=attempts"
                        + (firstId == null ? "+1" : "")
                        + " WHERE id IN (SELECT o.id FROM m2_writeback_outbox o WHERE o.status='PENDING'"
                        + " AND o.deleted_at IS NULL AND o.next_retry_at<=:now"
                        + " AND EXISTS(SELECT 1 FROM room_booking r WHERE r.id=o.booking_id AND"
                        + " ((o.action='CLAIM_ROOM' AND r.status='APPROVAL_PENDING_SYNC')"
                        + " OR (o.action='BLOCK_ROOM' AND r.status='APPROVED')"
                        + " OR (o.action='RELEASE_ROOM' AND r.status='CANCELLED')))"
                        + (firstId == null ? "" : " AND o.id=:id AND o.attempts=0 AND o.last_error IS NULL"
                        + " AND o.next_retry_at=o.created_at")
                        + " AND (o.action<>'RELEASE_ROOM' OR NOT EXISTS(SELECT 1 FROM m2_writeback_outbox b"
                        + " WHERE b.booking_id=o.booking_id AND b.action IN ('BLOCK_ROOM','CLAIM_ROOM') AND b.status<>'SENT'))"
                        + " ORDER BY o.next_retry_at,o.id LIMIT 50 FOR UPDATE OF o SKIP LOCKED)"
                        + " RETURNING id,booking_id,action,idempotency_key,payload::text,attempts,lease_version",
                new MapSqlParameterSource("now", BookingSubmissionRepository.at(now))
                        .addValue("lease", BookingSubmissionRepository.at(now.plusSeconds(120))).addValue("id", firstId),
                (rs, index) -> {
                    try {
                        return new Row(rs.getLong("id"), rs.getLong("booking_id"), rs.getString("action"),
                                rs.getString("idempotency_key"), json.readTree(rs.getString("payload")), rs.getInt("attempts"), rs.getLong("lease_version"));
                    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                        throw new IllegalStateException("Invalid writeback payload");
                    }
                });
    }

    public boolean sent(Row row, Instant now) {
        return jdbc.update("UPDATE m2_writeback_outbox SET status='SENT',last_error=NULL,sent_at=:now,updated_at=:now"
                        + " WHERE id=:id AND status='PENDING' AND lease_version=:version", params(row, now)) == 1;
    }

    public void failed(Row row, Duration delay, boolean dead, Instant now) {
        jdbc.update("UPDATE m2_writeback_outbox SET status=:status,last_error='M1_WRITEBACK_UNAVAILABLE',"
                        + "next_retry_at=:next,updated_at=:now WHERE id=:id AND status='PENDING' AND lease_version=:version",
                params(row, now).addValue("status", dead ? "DEAD" : "PENDING")
                        .addValue("next", BookingSubmissionRepository.at(now.plus(delay))));
    }

    private MapSqlParameterSource params(Row row, Instant now) {
        return new MapSqlParameterSource("id", row.id()).addValue("attempts", row.attempts()).addValue("version", row.lease())
                .addValue("now", BookingSubmissionRepository.at(now));
    }
}
