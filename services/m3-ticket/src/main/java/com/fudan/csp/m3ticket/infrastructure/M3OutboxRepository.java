package com.fudan.csp.m3ticket.infrastructure;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * M3 → M1 写回补偿队列（{@code V4__outbox_compensation.sql}，docs/02 §9.3）。
 *
 * <p>契约与 R-14 的顺序是"先提交本地状态、再调用外部服务"，因此写回失败时
 * 状态已经生效，只能靠这张表补：每次失败都必须留痕，<b>不允许静默丢弃</b>。</p>
 *
 * <p>抢占用"把 {@code next_retry_at} 推到认领窗口之后"而不是 {@code SELECT ... FOR UPDATE}：
 * 后台任务要在这里发 HTTP，握着行锁发请求会把重试串行化，
 * 而认领窗口到期后行会自然回到可扫描状态，进程崩溃也不会永久丢单。</p>
 */
@Repository
public class M3OutboxRepository {

    /** 认领窗口：远大于一次 HTTP 调用（连接 1s + 读 3s + 2 次重试）。 */
    private static final Duration CLAIM_WINDOW = Duration.ofMinutes(2);

    private final NamedParameterJdbcTemplate named;

    public M3OutboxRepository(NamedParameterJdbcTemplate named) {
        this.named = named;
    }

    /**
     * 记录一条待补偿的写回。
     *
     * <p>{@code ON CONFLICT} 命中同一个幂等键时把已有记录重新置为 PENDING：
     * 同一张工单的同一动作只应有一条补偿记录，重试历史写在 {@code attempts} 里，
     * 而不是堆出一串重复行让人工逐个确认。</p>
     *
     * @return outbox 记录 ID，直接回给调用方（契约 {@code details.outboxId}）
     */
    public long enqueue(long ticketId, DownstreamAction action, String lastError, Instant now) {
        Long id = named.queryForObject(
                "INSERT INTO m3_outbox (ticket_id, action, idempotency_key, status, attempts,"
                        + " next_retry_at, last_error, created_at, updated_at)"
                        + " VALUES (:ticketId, :action, :key, 'PENDING', 0, :now, :error, :now, :now)"
                        + " ON CONFLICT (idempotency_key) DO UPDATE"
                        + "   SET status = 'PENDING', next_retry_at = :now, last_error = :error,"
                        + "       updated_at = :now"
                        + "   WHERE m3_outbox.status <> 'SENT'"
                        + " RETURNING id",
                new MapSqlParameterSource("ticketId", ticketId)
                        .addValue("action", action.name())
                        .addValue("key", action.idempotencyKeyFor(ticketId))
                        .addValue("error", lastError)
                        .addValue("now", at(now)),
                Long.class);
        if (id != null) {
            return id;
        }
        // 记录已是 SENT：说明写回其实早已成功，调用方无需再等补偿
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
                rs.getString("action"),
                rs.getInt("attempts"));
        List<OutboxRow> rows = named.query(
                "UPDATE m3_outbox SET next_retry_at = :claimedUntil, attempts = attempts + 1,"
                        + " updated_at = :now"
                        + " WHERE id IN (SELECT id FROM m3_outbox"
                        + "              WHERE status = 'PENDING' AND next_retry_at <= :now"
                        + "              ORDER BY next_retry_at LIMIT :limit FOR UPDATE SKIP LOCKED)"
                        + " RETURNING id, ticket_id, action, attempts",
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

    /** 管理端"待补偿"列表用：某张工单是否还有未完成的写回。 */
    public Optional<String> findPendingStatus(long ticketId) {
        List<String> rows = named.queryForList(
                "SELECT status FROM m3_outbox WHERE ticket_id = :ticketId AND status <> 'SENT'"
                        + " ORDER BY id DESC LIMIT 1",
                new MapSqlParameterSource("ticketId", ticketId), String.class);
        return rows.stream().findFirst();
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    /** 一条待重试的写回。 */
    public record OutboxRow(long id, long ticketId, String action, int attempts) {

        public DownstreamAction downstreamAction() {
            return DownstreamAction.valueOf(action);
        }
    }
}
