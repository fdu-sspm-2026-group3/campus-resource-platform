package com.fudan.csp.m3ticket.infrastructure;

import java.sql.PreparedStatement;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 工单状态迁移的读写（表结构见 {@code V1__ticket_core.sql} / {@code V3__ticket_transition_idempotency.sql}）。
 *
 * <p>与 {@link TicketRepository} 分开：那个只负责"创建工单"这一条链路，
 * 本类负责"已有工单上的写操作"，两者的事务边界与幂等载体都不同
 * （创建用 {@code tickets.idempotency_key}，迁移用 {@code ticket_transitions.idempotency_key}）。</p>
 */
@Repository
public class TicketWorkflowRepository {

    private final NamedParameterJdbcTemplate named;
    private final JdbcTemplate jdbc;

    public TicketWorkflowRepository(NamedParameterJdbcTemplate named, JdbcTemplate jdbc) {
        this.named = named;
        this.jdbc = jdbc;
    }

    /**
     * 加载工单并加行锁，未找到或已软删除时返回空。
     *
     * <p>必须 {@code FOR UPDATE}：两个管理员同时点"派单"时，先读到状态的人才能写，
     * 后到者读到的是已派单后的状态，从而得到 409 而不是把处理人覆盖掉。
     * 只靠 UPDATE ... WHERE status = ? 也能防覆盖，但那样调用方分不清
     * "状态被别人改了"与"自己传错了 id"，错误码会落到 404/409 的随机一个。</p>
     */
    public Optional<TicketRow> lockById(long ticketId) {
        RowMapper<TicketRow> mapper = (rs, index) -> new TicketRow(
                rs.getLong("id"),
                rs.getString("ticket_no"),
                rs.getString("status"),
                rs.getObject("assignee_id", Long.class),
                rs.getLong("reporter_id"),
                rs.getLong("room_id"),
                rs.getObject("seat_id", Long.class),
                rs.getString("category"),
                rs.getBoolean("room_block_active"),
                rs.getString("repair_note"),
                toInstant(rs.getObject("dispatched_at", OffsetDateTime.class)));
        List<TicketRow> rows = named.query(
                "SELECT id, ticket_no, status, assignee_id, reporter_id, room_id, seat_id, category,"
                        + " room_block_active, repair_note, dispatched_at FROM tickets"
                        + " WHERE id = :id AND deleted_at IS NULL FOR UPDATE",
                new MapSqlParameterSource("id", ticketId), mapper);
        return rows.stream().findFirst();
    }

    /**
     * 按幂等键回读已记录的迁移；未用过该键时返回空。
     *
     * <p>回读的是<b>流转日志</b>本身，因为契约 §3 要求"同键重放不新增流转日志" ——
     * 约束对象就是它，回执也从它取（{@code to_status} 与 {@code occurred_at}）。</p>
     */
    public Optional<RecordedTransition> findTransitionByIdempotencyKey(String idempotencyKey) {
        RowMapper<RecordedTransition> mapper = (rs, index) -> new RecordedTransition(
                rs.getLong("ticket_id"),
                rs.getString("ticket_no"),
                rs.getString("action"),
                rs.getString("to_status"),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getString("request_fingerprint"),
                rs.getObject("operator_id", Long.class));
        List<RecordedTransition> rows = named.query(
                "SELECT t.ticket_id, t.action, t.to_status, t.occurred_at, t.request_fingerprint, t.operator_id,"
                        + " tk.ticket_no"
                        + " FROM ticket_transitions t JOIN tickets tk ON tk.id = t.ticket_id"
                        + " WHERE t.idempotency_key = :key",
                new MapSqlParameterSource("key", idempotencyKey), mapper);
        return rows.stream().findFirst();
    }

    public Optional<Long> findStartOperator(long ticketId) {
        return jdbc.query("SELECT operator_id FROM ticket_transitions"
                        + " WHERE ticket_id = ? AND action = 'START' ORDER BY id LIMIT 1",
                rs -> rs.next() ? Optional.ofNullable(rs.getObject(1, Long.class)) : Optional.empty(), ticketId);
    }

    /**
     * 推进状态并写对应的时间戳列。
     *
     * <p>时间戳用 {@code CASE} 一次写完，而不是由调用方决定更新哪几列：
     * 少写一列就破坏 V1 的状态/时间戳一致性约束（{@code ck_tickets_accepted_at} 等），
     * 而那种失败会以 500 的形式出现，很难定位。</p>
     *
     * <p>{@code room_block_active} <b>不在这里改</b>：它记录的是 M1 侧的真实状态，
     * 只能在写回成功之后置位。状态先变、写回后失败时该列必须保持原值，
     * 否则取消 / 验收就再也判断不出"还有一笔阻断需要释放"。</p>
     *
     * @return 受影响行数；0 表示状态已不是 {@code expectedStatus}
     */
    public int advance(long ticketId, String expectedStatus, String targetStatus, Instant occurredAt,
            String repairNote) {
        return named.update("UPDATE tickets SET status = :target, updated_at = :now,"
                        + " started_at   = CASE WHEN :target = 'IN_REPAIR'  THEN COALESCE(started_at, :now)"
                        + "                     ELSE started_at END,"
                        + " completed_at = CASE WHEN :target = 'COMPLETED'  THEN :now ELSE completed_at END,"
                        + " accepted_at  = CASE WHEN :target = 'ACCEPTED'   THEN :now ELSE accepted_at END,"
                        + " cancelled_at = CASE WHEN :target = 'CANCELLED'  THEN :now ELSE cancelled_at END,"
                        + " repair_note  = COALESCE(:repairNote, repair_note)"
                        + " WHERE id = :id AND status = :expected AND deleted_at IS NULL",
                new MapSqlParameterSource("id", ticketId)
                        .addValue("target", targetStatus)
                        .addValue("expected", expectedStatus)
                        .addValue("repairNote", repairNote)
                        .addValue("now", at(occurredAt)));
    }

    /**
     * {@code REPORTED → DISPATCHED}：同时写入处理人与首次派单时间。
     *
     * @return 受影响行数；0 表示状态已不是 {@code expectedStatus}
     */
    public int markDispatched(long ticketId, long assigneeId, Instant occurredAt, String expectedStatus) {
        return named.update("UPDATE tickets SET status = 'DISPATCHED', assignee_id = :assigneeId,"
                        + " dispatched_at = COALESCE(dispatched_at, :occurredAt), updated_at = :occurredAt"
                        + " WHERE id = :id AND status = :expectedStatus AND deleted_at IS NULL",
                new MapSqlParameterSource("id", ticketId)
                        .addValue("assigneeId", assigneeId)
                        .addValue("expectedStatus", expectedStatus)
                        .addValue("occurredAt", at(occurredAt)));
    }

    /**
     * 改派：只换处理人。
     *
     * <p>{@code dispatched_at} 不改写 —— 它记的是"这张单第一次被派出去的时间"，
     * 每次换人的时间点在流转日志的 {@code occurred_at} 里。</p>
     */
    public int replaceAssignee(long ticketId, long assigneeId, Instant occurredAt) {
        return named.update("UPDATE tickets SET assignee_id = :assigneeId, updated_at = :occurredAt"
                        + " WHERE id = :id AND status = 'DISPATCHED' AND deleted_at IS NULL",
                new MapSqlParameterSource("id", ticketId)
                        .addValue("assigneeId", assigneeId)
                        .addValue("occurredAt", at(occurredAt)));
    }

    /** 写回成功后同步本地"是否存在生效中阻断"的标记（REQ-X-001/002）。 */
    public void setRoomBlockActive(long ticketId, boolean active, Instant updatedAt) {
        named.update("UPDATE tickets SET room_block_active = :active, updated_at = :now WHERE id = :id",
                new MapSqlParameterSource("id", ticketId)
                        .addValue("active", active)
                        .addValue("now", at(updatedAt)));
    }

    /**
     * 追加一条流转日志；同键已被并发请求写入时返回空（不抛唯一约束异常）。
     *
     * <p>{@code ON CONFLICT (idempotency_key) WHERE idempotency_key IS NOT NULL} 必须与
     * {@code uq_transitions_idempotency_key} 的谓词一致，否则推断不到该索引。</p>
     */
    public Optional<Long> appendTransition(TransitionEntry entry) {
        String sql = "INSERT INTO ticket_transitions (ticket_id, from_status, to_status, action, source,"
                + " operator_id, note, occurred_at, idempotency_key, request_fingerprint)"
                + " VALUES (?, ?, ?, ?, 'USER', ?, ?, ?, ?, ?)"
                + " ON CONFLICT (idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING"
                + " RETURNING id";
        OffsetDateTime moment = at(entry.occurredAt());
        Long id = jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql);
            statement.setLong(1, entry.ticketId());
            statement.setString(2, entry.fromStatus());
            statement.setString(3, entry.toStatus());
            statement.setString(4, entry.action());
            statement.setLong(5, entry.operatorId());
            if (entry.note() == null) {
                statement.setNull(6, Types.VARCHAR);
            } else {
                statement.setString(6, entry.note());
            }
            statement.setObject(7, moment);
            statement.setString(8, entry.idempotencyKey());
            statement.setString(9, entry.requestFingerprint());
            return statement;
        }, resultSet -> resultSet.next() ? resultSet.getLong(1) : null);
        return Optional.ofNullable(id);
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    /**
     * 工单在迁移前的快照。
     *
     * <p>关系校验（是不是被派的人 / 是不是上报人）与写回判据（roomBlockActive）
     * 都要在同一把行锁下读取，分开查会出现"读时是 A、写时已是 B"。</p>
     *
     * <p>{@code seatId} / {@code category} 只给通知文案用（"教室 7 座位 12，空调"），
     * 不参与任何判定 —— 但一起读出来可以省掉一次查询，且保证文案与判定看到的是同一行。</p>
     */
    public record TicketRow(
            long id,
            String ticketNo,
            String status,
            Long assigneeId,
            long reporterId,
            long roomId,
            Long seatId,
            String category,
            boolean roomBlockActive,
            String repairNote,
            Instant dispatchedAt) {
    }

    /** 已落库的迁移，作为幂等回执。 */
    public record RecordedTransition(
            long ticketId,
            String ticketNo,
            String action,
            String toStatus,
            Instant occurredAt,
            String requestFingerprint,
            Long operatorId) {
    }

    /** 待追加的流转日志。 */
    public record TransitionEntry(
            long ticketId,
            String fromStatus,
            String toStatus,
            String action,
            long operatorId,
            String note,
            Instant occurredAt,
            String idempotencyKey,
            String requestFingerprint) {
    }
}
