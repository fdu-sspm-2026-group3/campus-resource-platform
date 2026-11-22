package com.fudan.csp.m3ticket.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.domain.ticket.OutboxAction;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 外发补偿队列：M1 写回 + d-notify 通知（{@code V4} / {@code V6}，docs/02 §9.3）。
 *
 * <p>契约与 R-14 的顺序是"先提交本地状态、再调用外部服务"，因此外发失败时
 * 状态已经生效，只能靠这张表补：每次失败都必须留痕，<b>不允许静默丢弃</b>。</p>
 *
 * <p>抢占用"把 {@code next_retry_at} 推到认领窗口之后"而不是 {@code SELECT ... FOR UPDATE}：
 * 后台任务要在这里发 HTTP，握着行锁发请求会把重试串行化，
 * 而认领窗口到期后行会自然回到可扫描状态，进程崩溃也不会永久丢单。</p>
 *
 * <p>通知的收件人与模板变量在<b>入队时快照</b>（{@code recipient_id} / {@code payload}）：
 * 补偿发生在几分钟后，那时处理人可能已被改派、工单可能已被取消，
 * 重新推导会发给错的人；排查 {@code DEAD} 时也需要知道当初打算发给谁。</p>
 */
@Repository
public class M3OutboxRepository {

    /** 认领窗口：远大于一次 HTTP 调用（连接 1s + 读 3s + 2 次重试）。 */
    private static final Duration CLAIM_WINDOW = Duration.ofMinutes(2);

    private final NamedParameterJdbcTemplate named;
    private final ObjectMapper json;

    public M3OutboxRepository(NamedParameterJdbcTemplate named, ObjectMapper json) {
        this.named = named;
        this.json = json;
    }

    /**
     * 记录一条待补偿的外发。
     *
     * <p>{@code ON CONFLICT} 命中同一个幂等键时把已有记录重新置为 PENDING：
     * 同一张工单的同一动作只应有一条补偿记录，重试历史写在 {@code attempts} 里，
     * 而不是堆出一串重复行让人工逐个确认。</p>
     *
     * @param recipientId 通知收件人；写回动作为 {@code null}
     * @param payload     通知模板变量；写回动作为 {@code null}
     * @return outbox 记录 ID，直接回给调用方（契约 {@code details.outboxId}）
     */
    public long enqueue(long ticketId, OutboxAction action, Long recipientId,
            Map<String, String> payload, String lastError, Instant now) {
        Object payloadJson = payload == null ? null : toJson(payload);
        Long id = named.queryForObject(
                "INSERT INTO m3_outbox (ticket_id, action, idempotency_key, status, attempts,"
                        + " next_retry_at, last_error, recipient_id, payload, created_at, updated_at)"
                        + " VALUES (:ticketId, :action, :key, 'PENDING', 0, :now, :error,"
                        + "         :recipientId, CAST(:payload AS jsonb), :now, :now)"
                        + " ON CONFLICT (idempotency_key) DO UPDATE"
                        + "   SET status = 'PENDING', next_retry_at = :now, last_error = :error,"
                        + "       updated_at = :now"
                        + "   WHERE m3_outbox.status <> 'SENT'"
                        + " RETURNING id",
                new MapSqlParameterSource("ticketId", ticketId)
                        .addValue("action", action.name())
                        .addValue("key", action.idempotencyKeyFor(ticketId))
                        .addValue("error", lastError)
                        .addValue("recipientId", recipientId)
                        .addValue("payload", payloadJson)
                        .addValue("now", at(now)),
                Long.class);
        if (id != null) {
            return id;
        }
        // 记录已是 SENT：说明这次外发其实早已成功，调用方无需再等补偿
        return named.queryForObject("SELECT id FROM m3_outbox WHERE idempotency_key = :key",
                new MapSqlParameterSource("key", action.idempotencyKeyFor(ticketId)), Long.class);
    }

    /**
     * 认领到点待重试的记录：把下次重试时间推到认领窗口之后，并累加尝试次数。
     *
     * @param limit 单轮最多认领多少条，避免一次把积压全部拉进内存
     */
    public List<OutboxRow> claimDue(Instant now, int limit) {
        RowMapper<OutboxRow> mapper = (rs, index) -> new OutboxRow(
                rs.getLong("id"),
                rs.getLong("ticket_id"),
                OutboxAction.valueOf(rs.getString("action")),
                rs.getInt("attempts"),
                rs.getObject("recipient_id", Long.class),
                rs.getString("payload"));
        List<OutboxRow> rows = named.query(
                "UPDATE m3_outbox SET next_retry_at = :claimedUntil, attempts = attempts + 1,"
                        + " updated_at = :now"
                        + " WHERE id IN (SELECT id FROM m3_outbox"
                        + "              WHERE status = 'PENDING' AND next_retry_at <= :now"
                        + "              ORDER BY next_retry_at LIMIT :limit FOR UPDATE SKIP LOCKED)"
                        + " RETURNING id, ticket_id, action, attempts, recipient_id, payload",
                new MapSqlParameterSource("now", at(now))
                        .addValue("claimedUntil", at(now.plus(CLAIM_WINDOW)))
                        .addValue("limit", limit), mapper);
        return rows;
    }

    public void markSent(long outboxId, Instant now) {
        named.update("UPDATE m3_outbox SET status = 'SENT', sent_at = :now, updated_at = :now,"
                        + " last_error = NULL WHERE id = :id",
                new MapSqlParameterSource("id", outboxId).addValue("now", at(now)));
    }

    /** 按 docs/02 §9.3 的退避表安排下一次重试。 */
    public void markRetry(long outboxId, int attempts, Duration backoff, String error, Instant now) {
        named.update("UPDATE m3_outbox SET next_retry_at = :next, last_error = :error, updated_at = :now"
                        + " WHERE id = :id",
                new MapSqlParameterSource("id", outboxId)
                        .addValue("next", at(now.plus(backoff)))
                        .addValue("error", error)
                        .addValue("now", at(now)));
    }

    /** 超过最大重试次数：置 DEAD，必须人工介入并登记到 docs/05（docs/02 §9.3）。 */
    public void markDead(long outboxId, String error, Instant now) {
        named.update("UPDATE m3_outbox SET status = 'DEAD', last_error = :error, updated_at = :now"
                        + " WHERE id = :id",
                new MapSqlParameterSource("id", outboxId)
                        .addValue("error", error)
                        .addValue("now", at(now)));
    }

    /**
     * 已知永远发不出去时直接置 DEAD（例如通知收件人算不出来）。
     *
     * <p>带 {@code status = 'PENDING'} 条件：{@code enqueue} 在同键已 SENT 时会返回那条
     * 历史记录的 ID，此时不能把它改成 DEAD —— 那会把一条真发出去的通知伪装成失败的。</p>
     */
    public void markDeadIfPending(long outboxId, String error, Instant now) {
        named.update("UPDATE m3_outbox SET status = 'DEAD', last_error = :error, updated_at = :now"
                        + " WHERE id = :id AND status = 'PENDING'",
                new MapSqlParameterSource("id", outboxId)
                        .addValue("error", error)
                        .addValue("now", at(now)));
    }

    /**
     * 管理端"待补偿"列表（REQ-X-007 / GAP-053）。
     *
     * <p>默认只列 {@code PENDING} 与 {@code DEAD}：{@code SENT} 是历史，
     * 除非明确要看已完成的。按 {@code status} 过滤时不做"默认值覆盖"——
     * 传了 {@code SENT} 就是要看已发送记录。</p>
     *
     * <p>排序用 {@code next_retry_at}：最该先处理的排在最前（DEAD 的 {@code next_retry_at}
     * 停在最后一次失败时间，因此会自然沉到后面，故再加 {@code status} 优先 DEAD）。</p>
     */
    public List<PendingRow> listPending(List<String> statuses, int limit) {
        String filter = statuses == null || statuses.isEmpty()
                ? " AND o.status IN ('PENDING', 'DEAD')"
                : " AND o.status IN (:statuses)";
        RowMapper<PendingRow> mapper = (rs, index) -> new PendingRow(
                rs.getLong("id"),
                rs.getLong("ticket_id"),
                rs.getString("ticket_no"),
                OutboxAction.valueOf(rs.getString("action")),
                rs.getString("status"),
                rs.getInt("attempts"),
                toInstant(rs.getObject("next_retry_at", OffsetDateTime.class)),
                rs.getString("last_error"),
                rs.getObject("recipient_id", Long.class),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("sent_at", OffsetDateTime.class)));
        MapSqlParameterSource params = new MapSqlParameterSource("limit", limit);
        if (statuses != null && !statuses.isEmpty()) {
            params.addValue("statuses", statuses);
        }
        return named.query(
                "SELECT o.id, o.ticket_id, o.action, o.status, o.attempts, o.next_retry_at,"
                        + " o.last_error, o.recipient_id, o.created_at, o.sent_at, t.ticket_no"
                        + " FROM m3_outbox o JOIN tickets t ON t.id = o.ticket_id"
                        + " WHERE true" + filter
                        + " ORDER BY CASE o.status WHEN 'DEAD' THEN 0 ELSE 1 END,"
                        + "          o.next_retry_at, o.id"
                        + " LIMIT :limit",
                params, mapper);
    }

    /** 待补偿列表的总数（与 {@link #listPending} 同一套筛选条件）。 */
    public long countPending(List<String> statuses) {
        String filter = statuses == null || statuses.isEmpty()
                ? " AND status IN ('PENDING', 'DEAD')"
                : " AND status IN (:statuses)";
        MapSqlParameterSource params = new MapSqlParameterSource();
        if (statuses != null && !statuses.isEmpty()) {
            params.addValue("statuses", statuses);
        }
        Long total = named.queryForObject("SELECT count(*) FROM m3_outbox WHERE true" + filter,
                params, Long.class);
        return total == null ? 0L : total;
    }

    /** 管理端"待补偿"列表用：某张工单是否还有未完成的外发。 */
    public Optional<String> findPendingStatus(long ticketId) {
        List<String> rows = named.queryForList(
                "SELECT status FROM m3_outbox WHERE ticket_id = :ticketId AND status <> 'SENT'"
                        + " ORDER BY id DESC LIMIT 1",
                new MapSqlParameterSource("ticketId", ticketId), String.class);
        return rows.stream().findFirst();
    }

    private String toJson(Map<String, String> payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法序列化通知模板变量", e);
        }
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    /**
     * 一条待重试的外发。
     *
     * @param recipientId 通知收件人，写回动作为 {@code null}
     * @param payloadJson 通知模板变量原文（JSON），写回动作为 {@code null}
     */
    public record OutboxRow(long id, long ticketId, OutboxAction action, int attempts,
            Long recipientId, String payloadJson) {
    }

    /** 待补偿列表的一行（含工单编号，便于人工直接定位）。 */
    public record PendingRow(long outboxId, long ticketId, String ticketNo, OutboxAction action,
            String status, int attempts, Instant nextRetryAt, String lastError, Long recipientId,
            Instant createdAt, Instant sentAt) {
    }
}
