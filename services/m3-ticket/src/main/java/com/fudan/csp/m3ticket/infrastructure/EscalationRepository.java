package com.fudan.csp.m3ticket.infrastructure;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 超时升级的扫描与标记（REQ-M3-004，{@code V6} 加的 {@code *_escalated_at} 列）。
 *
 * <p><b>为什么把标记列当锁用。</b>判重要与置位在同一条 {@code UPDATE} 里完成：
 * 先 {@code SELECT} 出过期的工单、再逐条 {@code UPDATE} 标记，会让两个实例
 * （或定时任务重入）各写一条升级日志，违背"升级恰好一次"。</p>
 *
 * <p><b>为什么不用 {@code SELECT ... FOR UPDATE}。</b>升级之后还要发通知，
 * 发通知要发 HTTP。握着行锁发请求会把整批升级串行化，一个慢响应拖住所有工单。
 * 这里的做法是：认领与写日志在同一个短事务里，通知只入队（本地写），
 * 真正的 HTTP 交给 outbox 调度器在事务外发。</p>
 */
@Repository
public class EscalationRepository {

    private final NamedParameterJdbcTemplate named;

    public EscalationRepository(NamedParameterJdbcTemplate named) {
        this.named = named;
    }

    /**
     * 认领"派单后长时间无人接单"的工单：把 {@code dispatch_escalated_at} 置为 now。
     *
     * @param cutoff 早于该时刻派出的才算超时（即 {@code now - dispatch-timeout}）
     */
    public List<OverdueRow> claimDispatchOverdue(Instant cutoff, Instant now, int limit) {
        return claim("dispatch", cutoff, now, limit);
    }

    /** 认领"维修中长时间未完工"的工单。 */
    public List<OverdueRow> claimRepairOverdue(Instant cutoff, Instant now, int limit) {
        return claim("repair", cutoff, now, limit);
    }

    private List<OverdueRow> claim(String stage, Instant cutoff, Instant now, int limit) {
        boolean dispatch = "dispatch".equals(stage);
        String status = dispatch ? "DISPATCHED" : "IN_REPAIR";
        String sinceColumn = dispatch ? "dispatched_at" : "started_at";
        String markColumn = dispatch ? "dispatch_escalated_at" : "repair_escalated_at";

        RowMapper<OverdueRow> mapper = (rs, index) -> new OverdueRow(
                rs.getLong("id"),
                rs.getString("ticket_no"),
                rs.getLong("reporter_id"),
                rs.getObject("assignee_id", Long.class),
                rs.getLong("room_id"),
                rs.getObject("seat_id", Long.class),
                rs.getString("category"),
                stage,
                toInstant(rs.getObject(sinceColumn, OffsetDateTime.class)));

        // 认领与返回用同一条语句（UPDATE ... RETURNING）：
        // 中间没有窗口可以让第二个扫描者读到同一行
        return named.query(
                "UPDATE tickets SET " + markColumn + " = :now, updated_at = :now"
                        + " WHERE id IN (SELECT id FROM tickets"
                        + "              WHERE status = '" + status + "'"
                        + "                AND deleted_at IS NULL"
                        + "                AND " + markColumn + " IS NULL"
                        + "                AND " + sinceColumn + " <= :cutoff"
                        + "              ORDER BY " + sinceColumn
                        + "              LIMIT :limit FOR UPDATE SKIP LOCKED)"
                        + " RETURNING id, ticket_no, reporter_id, assignee_id, room_id, seat_id,"
                        + "           category, " + sinceColumn,
                new MapSqlParameterSource("cutoff", at(cutoff))
                        .addValue("now", at(now))
                        .addValue("limit", limit),
                mapper);
    }

    /**
     * 写一条系统来源的流转日志（升级不改变状态，{@code from_status = to_status}）。
     *
     * <p>幂等由 {@code uq_transitions_idempotency_key} 兜底：即使标记列被人工清空、
     * 同一阶段被升级两次，这段历史也不会重复。冲突时返回 {@code false}。</p>
     *
     * @return 是否真的写入了新日志
     */
    public boolean appendSystemTransition(long ticketId, String status, String idempotencyKey,
            String note, Instant occurredAt) {
        Long id = named.queryForObject(
                "INSERT INTO ticket_transitions (ticket_id, from_status, to_status, action, source,"
                        + " operator_id, note, occurred_at, idempotency_key)"
                        + " VALUES (:ticketId, :status, :status, 'ESCALATE', 'SYSTEM',"
                        + "         NULL, :note, :at, :key)"
                        + " ON CONFLICT (idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING"
                        + " RETURNING id",
                new MapSqlParameterSource("ticketId", ticketId)
                        .addValue("status", status)
                        .addValue("note", note)
                        .addValue("at", at(occurredAt))
                        .addValue("key", idempotencyKey),
                Long.class);
        return id != null;
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    /**
     * 一条被认领的超时工单。
     *
     * @param stage {@code dispatch}（未接单）或 {@code repair}（未完工）
     * @param since 计时起点：{@code dispatched_at} 或 {@code started_at}
     */
    public record OverdueRow(long ticketId, String ticketNo, long reporterId, Long assigneeId,
            long roomId, Long seatId, String category, String stage, Instant since) {
    }
}
