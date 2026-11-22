package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import com.fudan.csp.m3ticket.domain.ticket.DownstreamUnavailableException;
import com.fudan.csp.m3ticket.domain.ticket.RoomBlockPort;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository.OutboxRow;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.DetailRow;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * outbox 补偿任务（REQ-X-007，docs/02 §9.3）。
 *
 * <p>退避表照 docs/02 定：5s → 15s → 45s → 5min → 15min → 1h，最多 8 次；
 * 用完仍失败则置 {@code DEAD}，必须人工介入并登记到 docs/05。
 * <b>不允许静默丢弃</b> —— 每次失败都留在 {@code last_error} 里。</p>
 *
 * <p>两条实现约束：</p>
 * <ul>
 *   <li>每轮只在<b>一个</b>事务里认领（{@code claimDue} 用认领窗口把行藏起来），
 *       真正的 HTTP 调用在事务外做 —— 否则一行失败会拖住整批</li>
 *   <li>重试同一个幂等键：M1 侧按 {@code source + sourceRef} 判重，
 *       重复调用只回首次结果，不会重复下架</li>
 * </ul>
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
    private final TicketQueryRepository tickets;
    private final TicketWorkflowRepository workflow;
    private final Clock clock;

    public OutboxDispatchService(M3OutboxRepository outbox, RoomBlockPort roomBlocks,
            TicketQueryRepository tickets, TicketWorkflowRepository workflow, Clock clock) {
        this.outbox = outbox;
        this.roomBlocks = roomBlocks;
        this.tickets = tickets;
        this.workflow = workflow;
        this.clock = clock;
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
            try {
                retryOnce(row);
                outbox.markSent(row.id(), now);
                workflow.setRoomBlockActive(row.ticketId(),
                        row.downstreamAction() == DownstreamAction.BLOCK_ROOM, now);
                sent++;
            } catch (DownstreamUnavailableException | IllegalStateException e) {
                scheduleNext(row, e, now);
            }
        }
        if (!rows.isEmpty()) {
            log.info("outbox 补偿一轮：认领 {} 条，成功 {} 条", rows.size(), sent);
        }
        return sent;
    }

    private void retryOnce(OutboxRow row) {
        DetailRow ticket = tickets.findDetail(row.ticketId())
                .orElseThrow(() -> new IllegalStateException("补偿目标工单已不存在：" + row.ticketId()));
        if (row.downstreamAction() == DownstreamAction.BLOCK_ROOM) {
            roomBlocks.block(ticket.ticketId(), ticket.roomId(), "补偿：工单 " + ticket.ticketNo() + " 维修中",
                    ticket.reporterId());
            return;
        }
        roomBlocks.release(ticket.ticketId(), "补偿：工单 " + ticket.ticketNo() + " 恢复座位");
    }

    private void scheduleNext(OutboxRow row, RuntimeException failure, Instant now) {
        String error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        if (row.attempts() >= BACKOFF.size()) {
            outbox.markDead(row.id(), error, now);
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
