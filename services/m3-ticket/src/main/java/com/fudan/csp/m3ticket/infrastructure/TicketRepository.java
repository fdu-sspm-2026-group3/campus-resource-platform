package com.fudan.csp.m3ticket.infrastructure;

import com.fudan.csp.m3ticket.domain.ticket.ReportTicketCommand;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 工单写库（表结构见 {@code V1__ticket_core.sql} / {@code V2__ticket_report_idempotency.sql}）。
 *
 * <p>Schema 的唯一来源是 Flyway（R-01），此处只发 SQL，不用 ORM 生成或改动结构。</p>
 */
@Repository
public class TicketRepository {

    /** 取号用的咨询锁键前缀；按业务日期加锁，避免跨天互相阻塞。 */
    private static final String LOCK_PREFIX = "m3-ticket-no:";

    private final NamedParameterJdbcTemplate named;
    private final JdbcTemplate jdbc;

    public TicketRepository(NamedParameterJdbcTemplate named, JdbcTemplate jdbc) {
        this.named = named;
        this.jdbc = jdbc;
    }

    /**
     * 按幂等键查已存在的工单；无键或键未用过时返回空。
     *
     * <p>必须与 {@link #insert} 在<b>同一事务</b>内调用，否则并发下两次请求会同时认为"键未用过"。</p>
     */
    public Optional<StoredTicket> findByIdempotencyKey(String idempotencyKey) {
        RowMapper<StoredTicket> mapper = (rs, index) -> new StoredTicket(
                rs.getLong("id"),
                rs.getString("ticket_no"),
                rs.getString("status"),
                rs.getLong("room_id"),
                rs.getObject("seat_id", Long.class),
                rs.getString("category"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getString("request_fingerprint"),
                rs.getLong("reporter_id"));
        List<StoredTicket> found = named.query(
                "SELECT id, ticket_no, status, room_id, seat_id, category, created_at, request_fingerprint, reporter_id"
                        + " FROM tickets WHERE idempotency_key = :key",
                new MapSqlParameterSource("key", idempotencyKey), mapper);
        return found.stream().findFirst();
    }

    /**
     * 生成当天下一个工单编号。
     *
     * <p>用事务级咨询锁串行化"读最大值 + 加一"，因为唯一索引只能保证不重复，
     * 不能保证连续；而契约示例 {@code T20261020001} 暗示同日从 001 起递增。</p>
     */
    public String nextTicketNo(String day, String prefix) {
        // pg_advisory_xact_lock 返回 void，不能用 queryForObject 取值，只借它阻塞到取得锁
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))",
                statement -> statement.setString(1, LOCK_PREFIX + day),
                resultSet -> null);
        Integer max = named.queryForObject(
                "SELECT COALESCE(MAX(CAST(SUBSTRING(ticket_no FROM 10) AS INTEGER)), 0)"
                        + " FROM tickets WHERE ticket_no LIKE :pattern",
                new MapSqlParameterSource("pattern", prefix + "%"), Integer.class);
        return TicketNoPolicy.format(day, (max == null ? 0 : max) + 1);
    }

    /**
     * 插入工单并返回主键；同键已被并发请求占用时返回空（不抛唯一约束异常）。
     *
     * <p>{@code ON CONFLICT ... WHERE idempotency_key IS NOT NULL} 必须与
     * {@code uq_tickets_idempotency_key} 这个部分唯一索引的谓词一致，否则推断不到索引。
     * 对于无键的工单（历史数据或后续内部写入）插入行为不变。</p>
     */
    public Optional<Long> insert(ReportTicketCommand command, String ticketNo, String idempotencyKey,
            String fingerprint, Instant createdAt) {
        String sql = "INSERT INTO tickets (ticket_no, status, room_id, seat_id, category, description,"
                + " images, contact_phone, reporter_id, idempotency_key, request_fingerprint,"
                + " created_at, updated_at)"
                + " VALUES (?, 'REPORTED', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT (idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING"
                + " RETURNING id";
        OffsetDateTime moment = createdAt.atOffset(ZoneOffset.UTC);
        Long id = jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql);
            statement.setString(1, ticketNo);
            statement.setLong(2, command.roomId());
            if (command.seatId() == null) {
                statement.setNull(3, Types.BIGINT);
            } else {
                statement.setLong(3, command.seatId());
            }
            statement.setString(4, command.category().name());
            statement.setString(5, command.description());
            statement.setArray(6, connection.createArrayOf("text", command.images().toArray()));
            statement.setString(7, command.contactPhone());
            statement.setLong(8, command.reporterId());
            statement.setString(9, idempotencyKey);
            statement.setString(10, fingerprint);
            statement.setObject(11, moment);
            statement.setObject(12, moment);
            return statement;
        }, resultSet -> resultSet.next() ? resultSet.getLong(1) : null);
        return Optional.ofNullable(id);
    }

    /**
     * 写首次创建（REPORT）的流转日志：{@code from_status} 必须为 NULL，来源为 USER。
     *
     * <p>数据库 {@code ck_transitions_report_from_null} 与
     * {@code ck_transitions_operator_by_source} 会兜底校验这三个值。</p>
     */
    public void insertReportTransition(long ticketId, long operatorId, Instant occurredAt) {
        named.update("INSERT INTO ticket_transitions"
                        + " (ticket_id, from_status, to_status, action, source, operator_id, occurred_at)"
                        + " VALUES (:ticketId, NULL, 'REPORTED', 'REPORT', 'USER', :operatorId, :occurredAt)",
                new MapSqlParameterSource("ticketId", ticketId)
                        .addValue("operatorId", operatorId)
                        .addValue("occurredAt", occurredAt.atOffset(ZoneOffset.UTC)));
    }

    /** 已落库工单的读取快照，仅包含幂等重放与响应构造所需的列。 */
    public record StoredTicket(
            long id,
            String ticketNo,
            String status,
            long roomId,
            Long seatId,
            String category,
            Instant createdAt,
            String requestFingerprint,
            long reporterId) {
    }
}
