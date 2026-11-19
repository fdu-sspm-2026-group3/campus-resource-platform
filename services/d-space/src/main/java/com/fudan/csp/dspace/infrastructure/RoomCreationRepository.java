package com.fudan.csp.dspace.infrastructure;

import com.fudan.csp.dspace.domain.RoomCreation;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RoomCreationRepository {
    private final JdbcTemplate jdbc;
    public RoomCreationRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public record Receipt(String hash, String response) {}

    public void lockKey(long actor, String key) {
        // Lock even the first attempt; collisions only serialize unrelated keys.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", rs -> { },
                actor + ":ROOM_CREATE:" + key);
    }

    public Optional<Receipt> receipt(long actor, String key) {
        // Tombstones retain their key identity, just like legacy availability receipts.
        return jdbc.query("SELECT request_hash,response_body::text FROM space_write_receipt "
                + "WHERE actor_id=? AND operation='ROOM_CREATE' AND idempotency_key=?",
                (r, n) -> new Receipt(r.getString(1), r.getString(2)), actor, key).stream().findFirst();
    }

    public long create(RoomCreation command, Instant now) {
        var time = Timestamp.from(now);
        long room = jdbc.queryForObject("INSERT INTO room "
                + "(name,location,department_id,capacity,floor,visibility,created_at,updated_at) "
                + "VALUES (?,?,?,?,?,?,?,?) RETURNING id", Long.class, command.name(), command.location(),
                command.departmentId(), command.capacity(), command.floor(), command.visibility(), time, time);
        for (var day : command.weekly()) {
            for (var window : day.windows()) {
                jdbc.update("INSERT INTO room_weekly_open_window "
                        + "(room_id,day_of_week,start_minute,end_minute,created_at,updated_at) VALUES (?,?,?,?,?,?)",
                        room, day.day(), window.from(), window.to(), time, time);
            }
        }
        for (var day : command.exceptions()) {
            long exception = jdbc.queryForObject("INSERT INTO room_open_exception "
                    + "(room_id,exception_date,reason,created_at,updated_at) VALUES (?,?,?,?,?) RETURNING id",
                    Long.class, room, java.sql.Date.valueOf(day.date()), day.reason(), time, time);
            for (var window : day.windows()) {
                jdbc.update("INSERT INTO room_open_exception_window "
                        + "(exception_id,start_minute,end_minute,created_at,updated_at) VALUES (?,?,?,?,?)",
                        exception, window.from(), window.to(), time, time);
            }
        }
        return room;
    }

    public void save(long actor, String key, long room, String hash, String response,
            UUID eventId, String event, Instant now) {
        var time = Timestamp.from(now);
        long receipt = jdbc.queryForObject("INSERT INTO space_write_receipt "
                + "(actor_id,operation,idempotency_key,room_id,request_hash,response_status,response_body,created_at) "
                + "VALUES (?,'ROOM_CREATE',?,?,?,201,CAST(? AS jsonb),?) RETURNING id", Long.class,
                actor, key, room, hash, response, time);
        jdbc.update("INSERT INTO space_write_audit_outbox "
                + "(receipt_id,event_id,payload,next_attempt_at,created_at,updated_at) "
                + "VALUES (?,?,CAST(? AS jsonb),?,?,?)", receipt, eventId, event, time, time, time);
    }
}
