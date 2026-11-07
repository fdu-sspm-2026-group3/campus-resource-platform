package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.domain.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationCreationRepository {
    public record Receipt(String hash,ReservationCreated response) {}
    public record ReuseSource(long seat, Duration duration) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public ReservationCreationRepository(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }
    public void lockRequest(long user,String key) {
        jdbc.execute("SET LOCAL lock_timeout='5s'");
        jdbc.query("SELECT pg_advisory_xact_lock(7101,hashtext(?))",r->{},user+":"+key);
    }
    /** All future room-block writers must acquire this same lock before changing room availability. */
    public void lockRoom(long room) {
        jdbc.query("SELECT pg_advisory_xact_lock(7102,hashtext(?))",r->{},Long.toString(room));
    }
    public Optional<Receipt> receipt(long user,String key) {
        return jdbc.query("SELECT request_hash,response::text FROM reservation_creation WHERE user_id=? AND idempotency_key=?",
                (r,n)->new Receipt(r.getString(1),decode(r.getString(2))),user,key).stream().findFirst();
    }
    public Optional<ReuseSource> reuseSource(long id, long user) {
        return jdbc.query("SELECT seat_id,time_from,time_to FROM seat_reservation WHERE id=? AND user_id=?",
                (row, index) -> new ReuseSource(row.getLong("seat_id"), Duration.between(
                        row.getTimestamp("time_from").toInstant(), row.getTimestamp("time_to").toInstant())),
                id, user).stream().findFirst();
    }
    public boolean matchesHistory(long id,long user,ReservationCommand q) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM seat_reservation WHERE id=? "
                +"AND user_id=? AND seat_id=? AND time_to-time_from=CAST(? AS interval))",Boolean.class,
                id,user,q.seatId(),Duration.between(q.timeFrom(),q.timeTo()).toSeconds()+" seconds"));
    }
    public long insert(long user,long room,ReservationCommand q,Instant now) {
        return jdbc.queryForObject("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status,created_at,updated_at) "
                +"VALUES (?,?,?,?,?,'RESERVED',?,?) RETURNING id",Long.class,q.seatId(),room,user,
                Timestamp.from(q.timeFrom()),Timestamp.from(q.timeTo()),Timestamp.from(now),Timestamp.from(now));
    }
    public void log(long user,ReservationCreated result,Instant now) {
        jdbc.update("INSERT INTO seat_state_change_log(seat_id,room_id,from_status,to_status,source,source_ref,operator,occurred_at) "
                +"VALUES (?,?,'AVAILABLE','RESERVED','M1_SELF',?,?,?)",result.seatId(),result.roomId(),
                Long.toString(result.reservationId()),Long.toString(user),Timestamp.from(now));
    }
    public void saveReceipt(long user,String key,String hash,ReservationCreated result,Instant now) {
        try {
            jdbc.update("INSERT INTO reservation_creation(user_id,idempotency_key,request_hash,response,created_at) VALUES (?,?,?,CAST(? AS jsonb),?)",
                    user,key,hash,json.writeValueAsString(result),Timestamp.from(now));
        } catch(JsonProcessingException e) { throw new IllegalStateException("无法保存预约响应",e); }
    }
    private ReservationCreated decode(String value) {
        try { return json.readValue(value,ReservationCreated.class); }
        catch(JsonProcessingException e) { throw new IllegalStateException("预约响应无法读取",e); }
    }
}
