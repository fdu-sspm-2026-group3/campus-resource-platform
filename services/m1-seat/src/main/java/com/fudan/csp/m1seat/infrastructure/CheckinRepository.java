package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.application.CheckinService.Result;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class CheckinRepository {
    public record Booking(long id,long user,long seat,long room,Instant from,Instant to,String status,Instant checkedIn) {}
    public record Receipt(String hash,Result result) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ReservationReminderRepository reminders;
    public CheckinRepository(JdbcTemplate jdbc,ObjectMapper json,ReservationReminderRepository reminders) { this.jdbc=jdbc; this.json=json; this.reminders=reminders; }
    public void lockKey(long user,String key) {
        jdbc.execute("SET LOCAL lock_timeout='5s'");
        jdbc.query("SELECT pg_advisory_xact_lock(7104,hashtext(?))",r->{},user+":"+key);
    }
    public Optional<Receipt> receipt(long user,String key) {
        return jdbc.query("SELECT request_hash,response::text FROM seat_checkin_receipt WHERE user_id=? AND request_key=?",
                (r,n)->{try {return new Receipt(r.getString(1),json.readValue(r.getString(2),Result.class));}
                    catch(Exception e) {throw new IllegalStateException("签到收据无法读取",e);}},user,key).stream().findFirst();
    }
    public Optional<Booking> booking(long id) {
        return jdbc.query("SELECT * FROM seat_reservation WHERE id=? FOR UPDATE",(r,n)->new Booking(id,r.getLong("user_id"),
                r.getLong("seat_id"),r.getLong("room_id"),r.getTimestamp("time_from").toInstant(),r.getTimestamp("time_to").toInstant(),
                r.getString("status"),r.getTimestamp("checked_in_at")==null?null:r.getTimestamp("checked_in_at").toInstant()),id)
                .stream().findFirst();
    }
    public Optional<String> code(long room,LocalDate date) {
        return jdbc.query("SELECT code FROM room_checkin_code WHERE room_id=? AND code_date=?",
                (r,n)->r.getString(1),room,date).stream().findFirst();
    }
    public void createCode(long room,LocalDate date,String value) {
        jdbc.update("INSERT INTO room_checkin_code(room_id,code_date,code) VALUES (?,?,?) ON CONFLICT DO NOTHING",room,date,value);
    }
    public Optional<Long> codeRoom(String code,LocalDate date) {
        return jdbc.query("SELECT room_id FROM room_checkin_code WHERE code=? AND code_date=?",
                (r,n)->r.getLong(1),code,date).stream().findFirst();
    }
    public void checkin(Booking b,Instant now) {
        jdbc.update("UPDATE seat_reservation SET status='CHECKED_IN',checked_in_at=?,updated_at=? WHERE id=?",
                Timestamp.from(now),Timestamp.from(now),b.id());
        jdbc.update("INSERT INTO seat_state_change_log(seat_id,room_id,from_status,to_status,source,source_ref,operator,occurred_at) "
                +"VALUES (?,?,'RESERVED','CHECKED_IN','M1_SELF',?,?,?)",b.seat(),b.room(),""+b.id(),""+b.user(),Timestamp.from(now));
        reminders.stop(b.id(),now);
    }
    public void save(long user,String key,String hash,Result result) {
        try { jdbc.update("INSERT INTO seat_checkin_receipt(user_id,request_key,request_hash,response) VALUES (?,?,?,CAST(? AS jsonb))",
                user,key,hash,json.writeValueAsString(result)); }
        catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new IllegalStateException("签到收据无法保存",e);}
    }
}
