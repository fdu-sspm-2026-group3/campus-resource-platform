package com.fudan.csp.dspace.infrastructure;

import com.fudan.csp.dspace.domain.SpaceData.Missing;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RoomAvailabilityRepository {
    private final JdbcTemplate jdbc;
    public RoomAvailabilityRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public record Receipt(String hash, String response) {}

    public void lockKey(long actor, String key) {
        // Transaction-scoped key lock also serializes first submissions before a receipt exists.
        // A hash collision only serializes unrelated requests; uniqueness uses the complete key.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                rs -> { }, actor + ":" + key);
    }

    public Optional<Receipt> receipt(long actor, String key) {
        // Keep soft-deleted receipts in the lookup: their keys must never become fresh writes.
        return jdbc.query("SELECT request_hash,response_body::text FROM room_availability_receipt "
                + "WHERE actor_id=? AND idempotency_key=?",
                (r, n) -> new Receipt(r.getString(1), r.getString(2)), actor, key).stream().findFirst();
    }

    public boolean lockRoom(long room) {
        return jdbc.query("SELECT active FROM room WHERE id=? AND deleted_at IS NULL FOR UPDATE",
                (r, n) -> r.getBoolean(1), room).stream().findFirst().orElseThrow(() -> new Missing("房间"));
    }

    public void setActive(long room, boolean active, Instant now) {
        jdbc.update("UPDATE room SET active=?,updated_at=? WHERE id=? AND deleted_at IS NULL",
                active, Timestamp.from(now), room);
    }

    public void save(long actor, String key, long room, String hash, String response,
            UUID eventId, String event, Instant now) {
        var timestamp = Timestamp.from(now);
        Long receipt = jdbc.queryForObject("INSERT INTO room_availability_receipt "
                + "(actor_id,idempotency_key,room_id,request_hash,response_status,response_body,created_at) "
                + "VALUES (?,?,?,?,200,CAST(? AS jsonb),?) RETURNING id", Long.class,
                actor, key, room, hash, response, timestamp);
        jdbc.update("INSERT INTO room_availability_audit_outbox "
                + "(receipt_id,event_id,payload,next_attempt_at,created_at,updated_at) "
                + "VALUES (?,?,CAST(? AS jsonb),?,?,?)", receipt, eventId, event, timestamp, timestamp, timestamp);
    }
}
