package com.fudan.csp.dspace.infrastructure;

import com.fudan.csp.dspace.domain.SpaceData.*;
import java.sql.Types;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SpaceQueryRepository {
    private final NamedParameterJdbcTemplate jdbc;
    private static final RowMapper<Room> ROOM = (r, n) -> new Room(r.getLong("id"), r.getString("name"),
            r.getString("location"), r.getLong("department_id"), r.getInt("capacity"), r.getBoolean("active"),
            r.getObject("floor", Integer.class), r.getString("visibility"));
    private static final RowMapper<Seat> SEAT = (r, n) -> new Seat(r.getLong("id"), r.getLong("room_id"),
            r.getString("seat_no"), PowerSocketType.valueOf(r.getString("power_socket_type")), r.getBoolean("active"));

    public SpaceQueryRepository(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public List<Room> rooms(Long department, Boolean active) {
        return jdbc.query("SELECT id,name,location,department_id,capacity,active,floor,visibility FROM room "
                + "WHERE deleted_at IS NULL AND v1_visible AND department_id=COALESCE(:department,department_id) "
                + "AND active=COALESCE(:active,active) ORDER BY id", new MapSqlParameterSource()
                .addValue("department", department, Types.BIGINT).addValue("active", active, Types.BOOLEAN), ROOM);
    }

    public Optional<Room> room(long id) {
        return jdbc.query("SELECT id,name,location,department_id,capacity,active,floor,visibility FROM room "
                + "WHERE id=:id AND v1_visible AND deleted_at IS NULL", new MapSqlParameterSource("id", id), ROOM)
                .stream().findFirst();
    }

    public List<Seat> seats(long roomId, PowerSocketType socket, Boolean active) {
        return jdbc.query("SELECT s.id,s.room_id,s.seat_no,s.power_socket_type,s.active FROM seat s "
                + "JOIN room r ON r.id=s.room_id WHERE s.room_id=:room AND s.deleted_at IS NULL "
                + "AND r.deleted_at IS NULL AND r.v1_visible AND s.power_socket_type=COALESCE(:socket,s.power_socket_type) "
                + "AND s.active=COALESCE(:active,s.active) ORDER BY s.id", new MapSqlParameterSource("room", roomId)
                .addValue("socket", socket == null ? null : socket.name(), Types.VARCHAR)
                .addValue("active", active, Types.BOOLEAN), SEAT);
    }

    public Optional<Seat> seat(long id) {
        return jdbc.query("SELECT s.id,s.room_id,s.seat_no,s.power_socket_type,s.active FROM seat s "
                + "JOIN room r ON r.id=s.room_id WHERE s.id=:id AND s.deleted_at IS NULL "
                + "AND r.deleted_at IS NULL AND r.v1_visible", new MapSqlParameterSource("id", id), SEAT).stream().findFirst();
    }
}
