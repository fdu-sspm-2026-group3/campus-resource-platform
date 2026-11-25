package com.fudan.csp.dspace.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.dspace.domain.RoomCreation;
import com.fudan.csp.dspace.domain.SpaceData.Missing;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SpaceManagementRepository {
    private final JdbcTemplate jdbc;
    public SpaceManagementRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public record Receipt(String hash, int status, String response) {}
    public record RoomRow(long id, String name, String location, Long department, int capacity,
            Integer floor, String visibility, boolean active, boolean v1Visible, String roomType) {}
    public record SeatRow(long id, long room, String localNumber, String globalNumber, String socket, boolean active) {}
    private RoomRow roomRow(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new RoomRow(r.getLong("id"), r.getString("name"), r.getString("location"),
                r.getObject("department_id", Long.class), r.getInt("capacity"), r.getObject("floor", Integer.class),
                r.getString("visibility"), r.getBoolean("active"), r.getBoolean("v1_visible"), r.getString("room_type"));
    }
    private SeatRow seatRow(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new SeatRow(r.getLong("id"), r.getLong("room_id"), r.getString("seat_no"),
                r.getString("global_seat_no"), r.getString("power_socket_type"), r.getBoolean("active"));
    }
    public List<RoomRow> rooms() {
        return jdbc.query("SELECT * FROM room WHERE deleted_at IS NULL ORDER BY id", this::roomRow);
    }
    public RoomRow room(long id, boolean lock) {
        return jdbc.query("SELECT * FROM room WHERE id=? AND deleted_at IS NULL" + (lock ? " FOR UPDATE" : ""),
                this::roomRow, id).stream().findFirst().orElseThrow(() -> new Missing("教室"));
    }
    public List<SeatRow> seats(long room) {
        return jdbc.query("SELECT * FROM seat WHERE room_id=? AND deleted_at IS NULL ORDER BY id", this::seatRow, room);
    }
    public SeatRow seat(long id) {
        return jdbc.query("SELECT * FROM seat WHERE id=? AND deleted_at IS NULL", this::seatRow, id)
                .stream().findFirst().orElseThrow(() -> new Missing("座位"));
    }
    public void lockKey(long actor, String operation, String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", r -> {},
                actor + ":" + operation + ":" + key);
    }
    public Optional<Receipt> receipt(long actor, String operation, String key) {
        return jdbc.query("SELECT request_hash,response_status,response_body::text FROM space_write_receipt "
                + "WHERE actor_id=? AND operation=? AND idempotency_key=?",
                (r,n) -> new Receipt(r.getString(1),r.getInt(2),r.getString(3)), actor, operation, key).stream().findFirst();
    }
    public long create(RoomCreation c, Long department, Instant now) {
        return jdbc.queryForObject("INSERT INTO room(name,location,department_id,capacity,floor,visibility,"
                + "v1_visible,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?) RETURNING id", Long.class,
                c.name(), c.location(), department, c.capacity(), c.floor(), c.visibility(), department != null,
                Timestamp.from(now), Timestamp.from(now));
    }
    public void update(long id, RoomCreation c, Long department, Instant now) {
        jdbc.update("UPDATE room SET name=?,location=?,department_id=?,capacity=?,floor=?,visibility=?,updated_at=? WHERE id=?",
                c.name(),c.location(),department,c.capacity(),c.floor(),c.visibility(),Timestamp.from(now),id);
    }
    public void roomType(long id, String type) {
        jdbc.update("UPDATE room SET room_type=? WHERE id=?",type,id);
    }
    public boolean hasActiveSeats(long room) {
        return jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM seat WHERE room_id=? AND active AND deleted_at IS NULL)",
                Boolean.class, room);
    }
    public void delete(long room, Instant now) {
        jdbc.update("UPDATE room SET deleted_at=?,updated_at=? WHERE id=?", Timestamp.from(now), Timestamp.from(now), room);
    }
    public void availability(long room, boolean active, Instant now) {
        jdbc.update("UPDATE room SET active=?,updated_at=? WHERE id=?", active, Timestamp.from(now), room);
    }
    public long createSeat(long room, String number, String socket, Instant now) {
        return jdbc.queryForObject("INSERT INTO seat(room_id,seat_no,power_socket_type,created_at,updated_at)"
                + " VALUES (?,?,?,?,?) RETURNING id", Long.class, room, number, socket, Timestamp.from(now), Timestamp.from(now));
    }
    public void updateSeat(long id, String number, String socket, boolean active, boolean v2, Instant now) {
        jdbc.update("UPDATE seat SET " + (v2 ? "global_seat_no" : "seat_no")
                + "=?,power_socket_type=?,active=?,updated_at=? WHERE id=?", number,socket,active,Timestamp.from(now),id);
    }
    public void deleteSeat(long id, Instant now) {
        // Keep identity, active state and both number projections; registries must never be freed.
        jdbc.update("UPDATE seat SET deleted_at=?,updated_at=? WHERE id=? AND deleted_at IS NULL",
                Timestamp.from(now),Timestamp.from(now),id);
    }
    public void reserveNumber(long seat, String number, Instant now) {
        // Registry rows survive deletion and renaming. A previous number cannot be reused, even by its old owner.
        jdbc.update("INSERT INTO space_seat_number(seat_no,seat_id,created_at,updated_at) VALUES (?,?,?,?)",
                number, seat, Timestamp.from(now), Timestamp.from(now));
    }
    public void save(long actor, String operation, String key, long room, String hash, int status,
            JsonNode response, UUID event, JsonNode payload, Instant now) {
        long receipt = jdbc.queryForObject("INSERT INTO space_write_receipt(actor_id,operation,idempotency_key,room_id,"
                + "request_hash,response_status,response_body,created_at) VALUES (?,?,?,?,?,?,CAST(? AS jsonb),?) RETURNING id",
                Long.class,actor,operation,key,room,hash,status,response == null ? null : response.toString(),Timestamp.from(now));
        jdbc.update("INSERT INTO space_write_audit_outbox(receipt_id,event_id,payload,next_attempt_at,created_at,updated_at)"
                + " VALUES (?,?,CAST(? AS jsonb),?,?,?)",receipt,event,payload.toString(),
                Timestamp.from(now),Timestamp.from(now),Timestamp.from(now));
    }
    public List<Map<String,Object>> weekly(long room) {
        return jdbc.queryForList("SELECT day_of_week,start_minute,end_minute FROM room_weekly_open_window "
                + "WHERE room_id=? AND deleted_at IS NULL ORDER BY day_of_week,start_minute", room);
    }
    public List<Map<String,Object>> exceptions(long room) {
        return jdbc.queryForList("SELECT id,exception_date,reason FROM room_open_exception WHERE room_id=? "
                + "AND deleted_at IS NULL ORDER BY exception_date", room);
    }
    public List<Map<String,Object>> exceptionWindows(long exception) {
        return jdbc.queryForList("SELECT start_minute,end_minute FROM room_open_exception_window WHERE exception_id=? "
                + "AND deleted_at IS NULL ORDER BY start_minute",exception);
    }
    public void replaceRules(long room, RoomCreation c, boolean weekly, boolean exceptions, Instant now) {
        var time = Timestamp.from(now);
        if (weekly) {
            jdbc.update("UPDATE room_weekly_open_window SET deleted_at=?,updated_at=? WHERE room_id=? AND deleted_at IS NULL",
                    time,time,room);
            for (var day : c.weekly()) for (var w : day.windows())
                jdbc.update("INSERT INTO room_weekly_open_window(room_id,day_of_week,start_minute,end_minute,created_at,updated_at)"
                        + " VALUES (?,?,?,?,?,?)",room,day.day(),w.from(),w.to(),time,time);
        }
        if (exceptions) {
            jdbc.update("UPDATE room_open_exception_window SET deleted_at=?,updated_at=? WHERE deleted_at IS NULL "
                    + "AND exception_id IN(SELECT id FROM room_open_exception WHERE room_id=? AND deleted_at IS NULL)",time,time,room);
            jdbc.update("UPDATE room_open_exception SET deleted_at=?,updated_at=? WHERE room_id=? AND deleted_at IS NULL",time,time,room);
            for (var day : c.exceptions()) {
                long id = jdbc.queryForObject("INSERT INTO room_open_exception(room_id,exception_date,reason,created_at,updated_at)"
                        + " VALUES (?,?,?,?,?) RETURNING id",Long.class,room,java.sql.Date.valueOf(day.date()),day.reason(),time,time);
                for (var w : day.windows()) jdbc.update("INSERT INTO room_open_exception_window"
                        + "(exception_id,start_minute,end_minute,created_at,updated_at) VALUES (?,?,?,?,?)",id,w.from(),w.to(),time,time);
            }
        }
    }
}
