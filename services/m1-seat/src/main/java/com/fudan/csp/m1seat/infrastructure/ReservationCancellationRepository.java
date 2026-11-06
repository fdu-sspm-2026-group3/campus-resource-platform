package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.domain.ReservationCreated;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationCancellationRepository {
    public record Preview(long room,long seat,Instant from,Instant to,String status) {}
    public record Receipt(long reservation,ReservationCreated response) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public ReservationCancellationRepository(JdbcTemplate jdbc,ObjectMapper json) {this.jdbc=jdbc; this.json=json;}
    public void lock(long user,String key) {
        jdbc.execute("SET LOCAL lock_timeout='5s'");
        jdbc.query("SELECT pg_advisory_xact_lock(7105,hashtext(?))",r->{},user+":"+key);
    }
    public Optional<Preview> preview(long id,long user) {
        return jdbc.query("SELECT room_id,seat_id,time_from,time_to,status FROM seat_reservation WHERE id=? AND user_id=?",(r,n)->new Preview(
                r.getLong(1),r.getLong(2),r.getTimestamp(3).toInstant(),r.getTimestamp(4).toInstant(),r.getString(5)),id,user).stream().findFirst();
    }
    public Optional<ReservationCreated> snapshot(long id,long user) {
        var cancelled=jdbc.query("SELECT response::text FROM reservation_cancel_receipt WHERE user_id=? AND reservation_id=? ORDER BY id LIMIT 1",
                (r,n)->decode(r.getString(1)),user,id);
        if(!cancelled.isEmpty()) return Optional.of(cancelled.get(0));
        return jdbc.query("SELECT response::text FROM reservation_creation WHERE user_id=? AND response->>'reservationId'=? "
                +"ORDER BY created_at,idempotency_key LIMIT 1",(r,n)->decode(r.getString(1)),user,""+id).stream().findFirst();
    }
    public Optional<Receipt> receipt(long user,String key) {
        return jdbc.query("SELECT reservation_id,response::text FROM reservation_cancel_receipt WHERE user_id=? AND request_key=?",
                (r,n)->new Receipt(r.getLong(1),decode(r.getString(2))),user,key).stream().findFirst();
    }
    public void cancel(CheckinRepository.Booking b,Instant now) {
        jdbc.update("UPDATE seat_reservation SET status='CANCELLED',updated_at=? WHERE id=?",Timestamp.from(now),b.id());
        jdbc.update("INSERT INTO seat_state_change_log(seat_id,room_id,from_status,to_status,source,source_ref,reason,operator,occurred_at) "
                +"VALUES (?,?,?,'AVAILABLE','M1_SELF',?,'USER_CANCELLED',?,?)",b.seat(),b.room(),b.status(),""+b.id(),""+b.user(),Timestamp.from(now));
    }
    public void save(long user,String key,long booking,ReservationCreated response) {
        try {jdbc.update("INSERT INTO reservation_cancel_receipt(user_id,request_key,reservation_id,response) VALUES (?,?,?,CAST(? AS jsonb))",
                user,key,booking,json.writeValueAsString(response));}
        catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new IllegalStateException("取消收据无法保存",e);}
    }
    private ReservationCreated decode(String value) {
        try {return json.readValue(value,ReservationCreated.class);}
        catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new IllegalStateException("预约快照无法读取",e);}
    }
}
