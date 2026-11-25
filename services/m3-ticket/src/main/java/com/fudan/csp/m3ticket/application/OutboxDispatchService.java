package com.fudan.csp.m3ticket.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import com.fudan.csp.m3ticket.domain.ticket.DownstreamUnavailableException;
import com.fudan.csp.m3ticket.domain.ticket.NotifyPort;
import com.fudan.csp.m3ticket.domain.ticket.OutboxAction;
import com.fudan.csp.m3ticket.domain.ticket.RoomBlockPort;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome.DownstreamEffect;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository.OutboxRow;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.DetailRow;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 外发补偿任务：M1 写回 + d-notify 通知（REQ-X-007，docs/02 §9.3）。
 *
 * <p>退避表照 docs/02 定：5s → 15s → 45s → 5min → 15min → 1h，最多 8 次；
 * 用完仍失败则置 {@code DEAD}，必须人工介入并登记到 docs/05。
 * <b>不允许静默丢弃</b> —— 每次失败都留在 {@code last_error} 里。</p>
 *
 * <p>两条实现约束：</p>
 * <ul>
 *   <li>每轮只在<b>一个</b>事务里认领（{@code claimDue} 用认领窗口把行藏起来），
 *       真正的 HTTP 调用在事务外做 —— 否则一行失败会拖住整批</li>
 *   <li>重试同一个幂等键：M1 按 {@code source + sourceRef} 判重、d-notify 按 {@code bizKey} 判重，
 *       重复调用只回首次结果，不会重复下架、也不会重复发通知</li>
 * </ul>
 *
 * <p>两类动作共用这条通道（{@code V6} 扩了 {@code action} 域），因此这里多了一个按动作分流的
 * 分支：写回动作用 {@link RoomBlockPort}，通知动作用 {@link NotifyPort}。
 * 分流只影响"调谁"，退避与 {@code DEAD} 语义完全一致。</p>
 */
@Service
public class OutboxDispatchService {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatchService.class);

    /** docs/02 §9.3 的退避表；第 n 次失败用第 n 个值，超出即 DEAD。 */
    private static final List<Duration> BACKOFF = List.of(
            Duration.ofSeconds(5),
            Duration.ofSeconds(15),
            Duration.ofSeconds(45),
            Duration.ofMinutes(5),
            Duration.ofMinutes(15),
            Duration.ofHours(1),
            Duration.ofHours(2),
            Duration.ofHours(4));

    private static final int BATCH_SIZE = 20;

    private final M3OutboxRepository outbox;
    private final RoomBlockPort roomBlocks;
    private final NotifyPort notifications;
    private final TicketQueryRepository tickets;
    private final TicketWorkflowRepository workflow;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public OutboxDispatchService(M3OutboxRepository outbox, RoomBlockPort roomBlocks,
            NotifyPort notifications, TicketQueryRepository tickets,
            TicketWorkflowRepository workflow, ObjectMapper json, Clock clock,
            TransactionTemplate transactions) {
        this.outbox = outbox;
        this.roomBlocks = roomBlocks;
        this.notifications = notifications;
        this.tickets = tickets;
        this.workflow = workflow;
        this.json = json;
        this.clock = clock;
        this.transactions = transactions;
    }

    /**
     * 生产环境的定时入口：默认 30 秒扫一次，可用配置覆盖（测试直接调 {@link #dispatchDue(Instant)}）。
     *
     * <p>两个间隔都用毫秒配置：Spring 的 {@code fixedDelayString} / {@code initialDelayString}
     * 只接受数字，写成 {@code 30s} 会在容器启动时抛 IllegalArgumentException ——
     * 这类错误发生在 refresh 阶段，表现为"所有测试上下文加载失败"，很难看出是配置格式问题。</p>
     */
    @Scheduled(fixedDelayString = "${m3.outbox.poll-interval-ms:30000}",
            initialDelayString = "${m3.outbox.initial-delay-ms:30000}")
    public void poll() {
        dispatchDue(clock.instant());
    }

    /**
     * 执行一轮补偿。
     *
     * @return 本轮已同步成功的条数，供测试断言与运维日志使用
     */
    public int dispatchDue(Instant now) {
        List<OutboxRow> rows = outbox.claimDue(now, BATCH_SIZE);
        int sent = 0;
        for (OutboxRow row : rows) {
            if (dispatch(row, now).sent()) sent++;
        }
        if (!rows.isEmpty()) {
            log.info("outbox 补偿一轮：认领 {} 条，成功 {} 条", rows.size(), sent);
        }
        return sent;
    }

    public DownstreamEffect dispatchInitial(long id) {
        Instant now = clock.instant();
        return outbox.claimInitial(id, now).map(row -> dispatch(row, now).effect()).orElse(null);
    }

    private DispatchResult dispatch(OutboxRow row, Instant now) {
        DownstreamEffect effect;
        try {
            effect = retryOnce(row);
        } catch (DownstreamUnavailableException | IllegalStateException e) {
            if (row.attempts() == 0) {
                // Keep the original behavior: first failure is immediately eligible
                // for compensation; only background failures consume the retry budget.
                outbox.markRetry(row.id(), 0, Duration.ZERO, e.getMessage(), now);
            } else {
                scheduleNext(row, e, now);
            }
            return new DispatchResult(false, null);
        }
        try {
            boolean acknowledged = Boolean.TRUE.equals(transactions.execute(status -> {
                // Use the same lock order as state transitions; HTTP has already ended.
                if (row.action().isRoomAction()) workflow.lockById(row.ticketId()).orElseThrow();
                if (!outbox.markSent(row, now)) return false;
                if (row.action().isRoomAction()) {
                    workflow.setRoomBlockActive(row.ticketId(), row.action() == OutboxAction.BLOCK_ROOM, now);
                }
                return true;
            }));
            return new DispatchResult(acknowledged, acknowledged ? effect : null);
        } catch (DataAccessException | TransactionException e) {
            log.warn("外发已响应但本地确认失败：outbox={} ticket={} exception={}",
                    row.id(), row.ticketId(), e.getClass().getSimpleName());
            return new DispatchResult(false, null);
        }
    }

    private record DispatchResult(boolean sent, DownstreamEffect effect) {}

    /** 按动作分流：写回 → M1，通知 → d-notify。 */
    private DownstreamEffect retryOnce(OutboxRow row) {
        if (!row.action().isRoomAction()) {
            notifications.send(row.action().idempotencyKeyFor(row.ticketId()),
                    row.action().templateCode(),
                    row.recipientId() == null ? 0L : row.recipientId(),
                    payload(row));
            return null;
        }
        DownstreamAction action = row.action().asDownstream();
        RoomWriteback request = row.payloadJson() == null
                ? legacyWriteback(row, action)
                : RoomWriteback.fromPayload(action, payload(row));
        if (row.action() == OutboxAction.BLOCK_ROOM) {
            var result = roomBlocks.block(row.ticketId(), request.roomId(), request.reason(), request.requestedBy());
            return new DownstreamEffect(action, true, result.affectedSeatCount(), null, List.of());
        }
        var result = roomBlocks.release(row.ticketId(), request.reason());
        return new DownstreamEffect(action, true, null, result.restoredSeatCount(), result.stillBlockedSeats());
    }

    /** Pre-snapshot rows use the original START operator from the committed transition. */
    private RoomWriteback legacyWriteback(OutboxRow row, DownstreamAction action) {
        DetailRow ticket = tickets.findDetail(row.ticketId())
                .orElseThrow(() -> new IllegalStateException("补偿目标工单已不存在：" + row.ticketId()));
        Long operator = action == DownstreamAction.BLOCK_ROOM
                ? workflow.findStartOperator(row.ticketId())
                        .orElseThrow(() -> new IllegalStateException("历史下架记录缺少开工操作者，需要人工核对"))
                : null;
        return RoomWriteback.of(action, ticket.ticketNo(), ticket.roomId(), operator);
    }

    /** 还原入队时保存的通知变量或写回参数。 */
    private Map<String, String> payload(OutboxRow row) {
        if (row.payloadJson() == null || row.payloadJson().isBlank()) {
            return Map.of();
        }
        try {
            return json.readValue(row.payloadJson(), new TypeReference<Map<String, String>>() { });
        } catch (Exception e) {
            // 快照是自己写的，读不回来说明数据被人工改坏：按不可重试处理，进 DEAD 等人看
            throw new IllegalStateException("无法解析外发快照：outbox " + row.id(), e);
        }
    }

    private void scheduleNext(OutboxRow row, RuntimeException failure, Instant now) {
        String error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        if (row.attempts() >= BACKOFF.size()) {
            outbox.markDead(row, error, now);
            log.error("outbox 补偿达到最大重试次数，转为 DEAD（需人工介入）：id={} ticket={} error={}",
                    row.id(), row.ticketId(), error);
            return;
        }
        Duration backoff = BACKOFF.get(row.attempts());
        outbox.markRetry(row.id(), row.attempts(), backoff, error, now);
        log.warn("outbox 补偿失败，{} 后重试：id={} attempt={} error={}",
                backoff, row.id(), row.attempts(), error);
    }
}
