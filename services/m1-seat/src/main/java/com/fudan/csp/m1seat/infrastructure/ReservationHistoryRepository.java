package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.domain.ReservationCreated;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ReservationHistoryRepository {
    public record Row(long id, long room, long seat, Instant from, Instant to, String status,
                      Instant checkedInAt, ReservationCreated snapshot, String maintenanceReason,
                      Instant maintenanceCancelledAt) {}
    public record Page(List<Row> rows, long total) {}

    private static final String WITH_SNAPSHOT = """
            SELECT b.id,b.room_id,b.seat_id,b.time_from,b.time_to,b.status,b.checked_in_at,
                   COALESCE(
                       (SELECT c.response FROM reservation_creation c
                        WHERE c.user_id=b.user_id AND c.response->>'reservationId'=b.id::text
                        ORDER BY c.created_at,c.idempotency_key LIMIT 1),
                       (SELECT c.response FROM reservation_cancel_receipt c
                        WHERE c.user_id=b.user_id AND c.reservation_id=b.id
                        ORDER BY c.id LIMIT 1)
                   )::text AS snapshot,
                   %s
            FROM (%s) b
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ReservationHistoryRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Optional<Row> detail(long user, long id) {
        String sql = WITH_SNAPSHOT.formatted("""
                n.payload->'variables'->>'reason' AS maintenance_reason,
                n.created_at AS maintenance_cancelled_at
                """, "SELECT * FROM seat_reservation WHERE user_id=? AND id=?")
                + " LEFT JOIN seat_maintenance_notice n ON n.reservation_id=b.id AND b.status='CANCELLED'";
        return jdbc.query(sql, this::row, user, id).stream().findFirst();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long user, Instant from, Instant to, int page, int size) {
        String filter = " WHERE user_id=?";
        List<Object> args = new ArrayList<>();
        args.add(user);
        if (from != null) {
            filter += " AND time_from<? AND time_to>?";
            args.add(PostgresTimeBounds.ceiling(to));
            args.add(PostgresTimeBounds.floor(from));
        }
        long total = jdbc.queryForObject("SELECT count(*) FROM seat_reservation" + filter, Long.class, args.toArray());
        long offset = (long) page * size;
        if (offset >= total) {
            return new Page(List.of(), total);
        }
        String window = "SELECT * FROM seat_reservation" + filter + " ORDER BY time_from DESC,id DESC LIMIT ? OFFSET ?";
        args.add(size);
        args.add(offset);
        String sql = WITH_SNAPSHOT.formatted(
                "NULL AS maintenance_reason, NULL::timestamptz AS maintenance_cancelled_at", window)
                + " ORDER BY b.time_from DESC,b.id DESC";
        return new Page(jdbc.query(sql, this::row, args.toArray()), total);
    }

    private Row row(ResultSet result, int index) throws SQLException {
        var checkedInAt = result.getTimestamp("checked_in_at");
        var cancelledAt = result.getTimestamp("maintenance_cancelled_at");
        return new Row(result.getLong("id"), result.getLong("room_id"), result.getLong("seat_id"),
                result.getTimestamp("time_from").toInstant(), result.getTimestamp("time_to").toInstant(),
                result.getString("status"), checkedInAt == null ? null : checkedInAt.toInstant(),
                snapshot(result.getString("snapshot")), result.getString("maintenance_reason"),
                cancelledAt == null ? null : cancelledAt.toInstant());
    }

    private ReservationCreated snapshot(String value) {
        if (value == null) {
            return null;
        }
        try {
            return json.readValue(value, ReservationCreated.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("预约快照无法读取", e);
        }
    }
}
