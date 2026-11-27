package com.fudan.csp.m1seat.infrastructure;

import com.fudan.csp.m1seat.api.SearchFailure;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 复用首次创建回执，读取截止不会修改或补造历史业务事实。 */
@Repository
public class ReservationDeadlineRepository {
    private final JdbcTemplate jdbc;
    public ReservationDeadlineRepository(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public Optional<Instant> saved(CheckinRepository.Booking booking) {
        var values=jdbc.queryForList("""
                SELECT response->>'checkinDeadline' FROM reservation_creation
                WHERE user_id=? AND response->>'reservationId'=?::text
                ORDER BY created_at,idempotency_key LIMIT 1
                """,String.class,booking.user(),Long.toString(booking.id()));
        if (values.isEmpty() || values.get(0)==null) return Optional.empty();
        try {
            Instant deadline=Instant.parse(values.get(0));
            if (!deadline.isAfter(booking.from())) throw new IllegalArgumentException();
            return Optional.of(deadline.isBefore(booking.to()) ? deadline : booking.to());
        } catch (java.time.DateTimeException | IllegalArgumentException invalid) {
            throw new SearchFailure(503,"UPSTREAM_UNAVAILABLE","预约截止快照不可用");
        }
    }
}
