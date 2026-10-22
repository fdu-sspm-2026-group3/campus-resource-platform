package com.fudan.csp.m1seat.infrastructure;

import com.fudan.csp.m1seat.domain.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SeatSearchRepository {
    public record State(List<RoomBlockWindow> blocks,Map<Long,List<ReservationWindow>> reservations) {}
    private final JdbcTemplate jdbc;
    public SeatSearchRepository(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public State state(SeatSearchCriteria q) {
        var blocks=jdbc.query("SELECT source,source_ref,time_from,time_to FROM room_block "
                + "WHERE room_id=? AND status='ACTIVE' AND (time_from IS NULL OR time_from<?) "
                + "AND (time_to IS NULL OR time_to>?)",(r,n)->new RoomBlockWindow(r.getString(1),r.getString(2),
                        instant(r.getTimestamp(3)),instant(r.getTimestamp(4))),q.roomId(),Timestamp.from(q.to()),Timestamp.from(q.from()));
        Map<Long,List<ReservationWindow>> reservations=new HashMap<>();
        jdbc.query("SELECT seat_id,status,time_from,time_to FROM seat_reservation WHERE room_id=? "
                + "AND status IN ('RESERVED','CHECKED_IN') AND time_from<? AND time_to>?",r->{
                    reservations.computeIfAbsent(r.getLong(1),k->new ArrayList<>()).add(new ReservationWindow(
                            r.getString(2),r.getTimestamp(3).toInstant(),r.getTimestamp(4).toInstant()));
                },q.roomId(),Timestamp.from(q.to()),Timestamp.from(q.from()));
        return new State(blocks,reservations);
    }
    private static Instant instant(Timestamp t) { return t==null?null:t.toInstant(); }
}
