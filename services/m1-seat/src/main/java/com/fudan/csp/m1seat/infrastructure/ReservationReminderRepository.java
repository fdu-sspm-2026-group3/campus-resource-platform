package com.fudan.csp.m1seat.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationReminderRepository {
    public record Task(long id,long reservation,String kind,String payload,Instant sendAt,String state,boolean started,String messageId) {}
    public record Candidate(long id,long reservation) {}
    private final JdbcTemplate jdbc;
    public ReservationReminderRepository(JdbcTemplate jdbc) {this.jdbc=jdbc;}
    public void plan(long booking,String kind,String payload,Instant due,Instant now) {
        jdbc.update("INSERT INTO seat_reminder(reservation_id,kind,payload,send_at,next_attempt_at) VALUES (?,?,CAST(? AS jsonb),?,?)",
                booking,kind,payload,Timestamp.from(due),Timestamp.from(now));
    }
    public List<Candidate> candidates(Instant now) {
        return jdbc.query("SELECT r.id,r.reservation_id FROM seat_reminder r JOIN seat_reservation b ON b.id=r.reservation_id "
                +"WHERE r.next_attempt_at<=? AND ((r.state IN ('PENDING','CANCEL_PENDING') AND "
                +"(r.kind='BEFORE' OR r.send_at<=? OR b.status<>'RESERVED')) OR (r.state='ACCEPTED' AND b.status<>'RESERVED')) "
                +"ORDER BY r.next_attempt_at,r.id LIMIT 50",(r,n)->new Candidate(r.getLong(1),r.getLong(2)),Timestamp.from(now),Timestamp.from(now));
    }
    public Task lock(long id) {
        jdbc.execute("SET LOCAL lock_timeout='5s'");
        return jdbc.query("SELECT * FROM seat_reminder WHERE id=? FOR UPDATE",(r,n)->new Task(r.getLong("id"),r.getLong("reservation_id"),
                r.getString("kind"),r.getString("payload"),r.getTimestamp("send_at").toInstant(),r.getString("state"),
                r.getBoolean("dispatch_started"),r.getString("message_id")),id).get(0);
    }
    public void start(long id) {jdbc.update("UPDATE seat_reminder SET dispatch_started=true WHERE id=?",id);}
    public void state(long id,String state,String messageId) {
        jdbc.update("UPDATE seat_reminder SET state=?,message_id=COALESCE(?,message_id) WHERE id=?",state,messageId,id);
    }
    public void retry(long id,Instant now,String state) {
        jdbc.update("UPDATE seat_reminder SET state=?,attempts=attempts+1,next_attempt_at=? WHERE id=?",
                state,Timestamp.from(now.plusSeconds(30)),id);
    }
    public void stop(long booking,Instant now) {
        jdbc.update("UPDATE seat_reminder SET state=CASE WHEN dispatch_started THEN 'CANCEL_PENDING' ELSE 'SUPPRESSED' END, "
                +"next_attempt_at=? WHERE reservation_id=? AND state IN ('PENDING','ACCEPTED','CANCEL_PENDING')",Timestamp.from(now),booking);
    }
}
