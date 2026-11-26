package com.fudan.csp.m1seat.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SeatExpiryRepository {
    public record Candidate(long id,long room,long user) {}
    private final JdbcTemplate jdbc;
    private final ReservationReminderRepository reminders;
    private final ReservationAuditRepository audit;
    public SeatExpiryRepository(JdbcTemplate jdbc,ReservationReminderRepository reminders,ReservationAuditRepository audit) {
        this.jdbc=jdbc; this.reminders=reminders; this.audit=audit;
    }
    public List<Candidate> candidates(Instant now,int minutes) {
        return jdbc.query("SELECT id,room_id,user_id FROM seat_reservation WHERE status='RESERVED' "
                +"AND (time_from<=? OR time_to<=?) ORDER BY time_from,id LIMIT 100",
                (r,n)->new Candidate(r.getLong(1),r.getLong(2),r.getLong(3)),Timestamp.from(now.minusSeconds(minutes*60L)),Timestamp.from(now));
    }
    public void expire(CheckinRepository.Booking b,Instant now) {
        jdbc.update("UPDATE seat_reservation SET status='VIOLATED',updated_at=? WHERE id=?",Timestamp.from(now),b.id());
        jdbc.update("INSERT INTO seat_violation(reservation_id,user_id,room_id,seat_id,reason,occurred_at) VALUES (?,?,?,?,'CHECKIN_TIMEOUT',?)",
                b.id(),b.user(),b.room(),b.seat(),Timestamp.from(now));
        jdbc.update("INSERT INTO seat_state_change_log(seat_id,room_id,from_status,to_status,source,source_ref,reason,operator,occurred_at) "
                +"VALUES (?,?,'RESERVED','AVAILABLE','M1_SELF',?,'CHECKIN_TIMEOUT','m1-seat:expiry',?)",
                b.seat(),b.room(),""+b.id(),Timestamp.from(now));
        jdbc.update("INSERT INTO seat_violation_outbox(reservation_id,user_id,room_id,seat_id,time_from,next_attempt_at) VALUES (?,?,?,?,?,?)",
                b.id(),b.user(),b.room(),b.seat(),Timestamp.from(b.from()),Timestamp.from(now));
        reminders.stop(b.id(),now);
        audit.enqueue(b.id(),ReservationAuditRepository.Kind.VIOLATED,b.status(),null,now,null);
    }
}
