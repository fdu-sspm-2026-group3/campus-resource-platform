package com.fudan.csp.dspace.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OpenWindowRepository {
    public record Minutes(int start, int end) {}
    public record ExceptionDay(long id, String reason) {}
    private final JdbcTemplate jdbc;
    public OpenWindowRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public Optional<ExceptionDay> exception(long room, LocalDate date) {
        return jdbc.query("SELECT id,reason FROM room_open_exception WHERE room_id=? "
                + "AND exception_date=? AND deleted_at IS NULL", (r,n) -> new ExceptionDay(r.getLong(1),r.getString(2)),
                room, java.sql.Date.valueOf(date)).stream().findFirst();
    }
    public List<Minutes> exceptionWindows(long id) {
        return jdbc.query("SELECT start_minute,end_minute FROM room_open_exception_window "
                + "WHERE exception_id=? AND deleted_at IS NULL ORDER BY start_minute,end_minute",
                (r,n) -> new Minutes(r.getInt(1),r.getInt(2)), id);
    }
    public List<Minutes> weeklyWindows(long room, LocalDate date) {
        return jdbc.query("SELECT start_minute,end_minute FROM room_weekly_open_window "
                + "WHERE room_id=? AND day_of_week=? AND deleted_at IS NULL ORDER BY start_minute,end_minute",
                (r,n) -> new Minutes(r.getInt(1),r.getInt(2)), room, date.getDayOfWeek().getValue());
    }
}
