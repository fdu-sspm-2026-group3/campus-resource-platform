package com.fudan.csp.m1seat.infrastructure;

import com.fudan.csp.m1seat.domain.OpenWindow;
import com.fudan.csp.m1seat.domain.RoomMetrics.SeatSpan;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class RoomStatisticsRepository {
    public record Facts(List<SeatSpan> reservations, long completed, long violations) {}

    private final NamedParameterJdbcTemplate jdbc;

    public RoomStatisticsRepository(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<Long, Facts> facts(List<Long> rooms, Instant from, Instant to) {
        if (rooms.isEmpty()) {
            return Map.of();
        }
        var args = Map.of("rooms", rooms, "from", Timestamp.from(from), "to", Timestamp.from(to));
        Map<Long, List<SeatSpan>> reservations = new HashMap<>();
        jdbc.query("""
                SELECT room_id,seat_id,time_from,time_to FROM seat_reservation
                WHERE room_id IN (:rooms) AND time_from<:to AND time_to>:from
                  AND status IN ('RESERVED','CHECKED_IN','COMPLETED')
                """, args, row -> {
                    var interval = new OpenWindow(row.getTimestamp("time_from").toInstant(),
                            row.getTimestamp("time_to").toInstant());
                    reservations.computeIfAbsent(row.getLong("room_id"), id -> new ArrayList<>())
                            .add(new SeatSpan(row.getLong("seat_id"), interval));
                });
        var completed = counts("""
                SELECT room_id,count(*) FROM seat_reservation
                WHERE room_id IN (:rooms) AND status='COMPLETED' AND time_from>=:from AND time_from<:to
                GROUP BY room_id
                """, args);
        var violations = counts("""
                SELECT room_id,count(*) FROM seat_violation
                WHERE room_id IN (:rooms) AND occurred_at>=:from AND occurred_at<:to
                GROUP BY room_id
                """, args);
        Map<Long, Facts> result = new HashMap<>();
        for (long room : rooms) {
            result.put(room, new Facts(List.copyOf(reservations.getOrDefault(room, List.of())),
                    completed.getOrDefault(room, 0L), violations.getOrDefault(room, 0L)));
        }
        return Map.copyOf(result);
    }

    private Map<Long, Long> counts(String sql, Map<String, ?> args) {
        Map<Long, Long> counts = new HashMap<>();
        jdbc.query(sql, args, row -> { counts.put(row.getLong(1), row.getLong(2)); });
        return counts;
    }
}
