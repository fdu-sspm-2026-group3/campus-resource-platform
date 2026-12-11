package com.fudan.csp.m1seat.infrastructure;

import java.time.Instant;
import com.fudan.csp.m1seat.domain.ViolationBanPolicy.Event;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class SeatViolationRepository {
    public record Row(long id,long reservation,long user,long room,long seat,String roomName,String seatNo,
                      String reason,Instant occurred) {}
    public record Page(List<Row> items,long total) {}
    private final JdbcTemplate jdbc;
    public SeatViolationRepository(JdbcTemplate jdbc) {this.jdbc=jdbc;}

    public void lockUser(long user) {
        jdbc.query("SELECT pg_advisory_xact_lock(7106,hashtext(?))",r->{},Long.toString(user));
    }
    public List<Event> events(long user,Instant now) {
        return jdbc.query("""
                SELECT id,occurred_at FROM seat_violation WHERE user_id=? AND occurred_at<=?
                AND id>COALESCE((SELECT max(through_violation_id) FROM seat_violation_release WHERE user_id=?),0)
                ORDER BY occurred_at,id
                """,(r,n)->new Event(r.getLong(1),r.getTimestamp(2).toInstant()),user,PostgresTimeBounds.floor(now),user);
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Page page(Long user,int page,int size) {
        String where=user==null?"":" WHERE user_id=?";
        var args=new ArrayList<>();
        if(user!=null) args.add(user);
        long total=jdbc.queryForObject("SELECT count(*) FROM seat_violation"+where,Long.class,args.toArray());
        long offset=(long)page*size;
        if(offset>=total) return new Page(List.of(),total);
        args.add(size); args.add(offset);
        var items=jdbc.query("""
                SELECT v.id,v.reservation_id,v.user_id,v.room_id,v.seat_id,s.room_name,s.seat_no,v.reason,v.occurred_at
                FROM (
                    SELECT * FROM seat_violation%s ORDER BY occurred_at DESC,id DESC LIMIT ? OFFSET ?
                ) v
                LEFT JOIN LATERAL (
                    SELECT response->>'roomName' AS room_name,response->>'seatNo' AS seat_no
                    FROM reservation_creation c
                    WHERE c.user_id=v.user_id AND c.response->>'reservationId'=v.reservation_id::text
                    ORDER BY c.created_at,c.idempotency_key LIMIT 1
                ) s ON TRUE
                ORDER BY v.occurred_at DESC,v.id DESC
                """.formatted(where),(r,n)->new Row(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),
                r.getString(6),r.getString(7),r.getString(8),r.getTimestamp(9).toInstant()),args.toArray());
        return new Page(items,total);
    }
}
