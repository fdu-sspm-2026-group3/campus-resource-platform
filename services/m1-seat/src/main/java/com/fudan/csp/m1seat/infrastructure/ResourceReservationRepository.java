package com.fudan.csp.m1seat.infrastructure;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ResourceReservationRepository {
    public record Row(long reservationId, long roomId, long seatId, Instant timeFrom, Instant timeTo, String status) {}
    public record Page(List<Row> items, int page, int size, long total) {}
    private final JdbcTemplate jdbc;
    public ResourceReservationRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(Instant from, Instant to, Long room, Long seat, String status, int page, int size) {
        String filter = " WHERE time_from<? AND time_to>?";
        var args = new ArrayList<Object>();
        args.add(PostgresTimeBounds.ceiling(to)); args.add(PostgresTimeBounds.floor(from));
        if (room != null) { filter += " AND room_id=?"; args.add(room); }
        if (seat != null) { filter += " AND seat_id=?"; args.add(seat); }
        if (status != null) { filter += " AND status=?"; args.add(status); }
        long total = jdbc.queryForObject("SELECT count(*) FROM seat_reservation" + filter, Long.class, args.toArray());
        if ((long) page * size >= total) return new Page(List.of(), page, size, total);
        args.add(size); args.add((long) page * size);
        var rows = jdbc.query("SELECT id,room_id,seat_id,time_from,time_to,status FROM seat_reservation" + filter
                + " ORDER BY time_from ASC,id ASC LIMIT ? OFFSET ?", (result, index) -> new Row(
                result.getLong("id"), result.getLong("room_id"), result.getLong("seat_id"),
                result.getTimestamp("time_from").toInstant(), result.getTimestamp("time_to").toInstant(),
                result.getString("status")), args.toArray());
        return new Page(List.copyOf(rows), page, size, total);
    }
}
