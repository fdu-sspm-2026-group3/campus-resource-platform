package com.fudan.csp.m1seat.infrastructure;

import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SeatStateHistoryRepository {
    public record Entry(Instant occurredAt,String fromStatus,String toStatus,String source,
            String sourceRef,String reason,String operator) {}
    private final JdbcTemplate jdbc;
    public SeatStateHistoryRepository(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public List<Entry> entries(long seat,Instant from,Instant to) {
        String sql="SELECT occurred_at,from_status,to_status,source,source_ref,reason,operator "
                +"FROM seat_state_change_log WHERE seat_id=?";
        List<Object> args=new ArrayList<>(); args.add(seat);
        if(from!=null) {
            sql+=" AND occurred_at>=? AND occurred_at<?";
            args.add(PostgresTimeBounds.ceiling(from)); args.add(PostgresTimeBounds.ceiling(to));
        }
        return jdbc.query(sql+" ORDER BY occurred_at,id",(r,n)->new Entry(r.getTimestamp(1).toInstant(),
                r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7)),args.toArray());
    }
}
