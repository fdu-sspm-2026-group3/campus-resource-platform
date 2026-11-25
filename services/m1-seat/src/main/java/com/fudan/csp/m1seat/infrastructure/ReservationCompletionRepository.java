package com.fudan.csp.m1seat.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationCompletionRepository {
    public record Candidate(long id,long room) {}
    private final JdbcTemplate jdbc;
    private final ReservationAuditRepository audit;
    public ReservationCompletionRepository(JdbcTemplate jdbc,ReservationAuditRepository audit) {
        this.jdbc=jdbc; this.audit=audit;
    }
    public List<Candidate> candidates(Instant now) {
        return jdbc.query("SELECT id,room_id FROM seat_reservation WHERE status='CHECKED_IN' "
                +"AND checked_in_at IS NOT NULL AND time_to<=? ORDER BY time_to,id LIMIT 100",
                (row,index)->new Candidate(row.getLong(1),row.getLong(2)),Timestamp.from(now));
    }
    /** Called after the shared room and booking locks, inside the original completion transaction. */
    public void complete(CheckinRepository.Booking booking,Instant now) {
        int updated=jdbc.update("UPDATE seat_reservation SET status='COMPLETED',updated_at=? "
                +"WHERE id=? AND status='CHECKED_IN' AND checked_in_at IS NOT NULL",
                Timestamp.from(now),booking.id());
        if(updated!=1) throw new IllegalStateException("预约完成状态竞争");
        jdbc.update("INSERT INTO seat_state_change_log"
                +"(seat_id,room_id,from_status,to_status,source,source_ref,reason,operator,occurred_at) "
                +"VALUES (?,?,'CHECKED_IN','AVAILABLE','M1_SELF',?,'RESERVATION_COMPLETED','system',?)",
                booking.seat(),booking.room(),Long.toString(booking.id()),Timestamp.from(now));
        audit.enqueue(booking.id(),ReservationAuditRepository.Kind.COMPLETED,booking.status(),null,now,null);
    }
}
