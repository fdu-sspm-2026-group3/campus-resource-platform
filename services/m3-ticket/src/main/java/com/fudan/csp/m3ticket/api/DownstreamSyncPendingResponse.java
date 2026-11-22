package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome;
import java.util.Map;

/**
 * 202 响应体（契约 {@code DownstreamSyncPendingResponse}）。
 *
 * <p>语义是"本地已成功、下游待补偿"，<b>不是</b>失败：调用方不应重试本接口
 * （重试会拿到幂等回执，然后仍然不知道座位到底下架了没有），
 * 而应查看工单状态或等后台补偿完成。因此 {@code code} 只有
 * {@code DOWNSTREAM_SYNC_PENDING} 一个取值。</p>
 */
public record DownstreamSyncPendingResponse(String code, String message, String traceId,
        Map<String, Object> details) {

    static DownstreamSyncPendingResponse of(TransitionOutcome outcome, String traceId) {
        boolean blocking = outcome.downstream().action().name().equals("BLOCK_ROOM");
        return new DownstreamSyncPendingResponse(
                ErrorCode.DOWNSTREAM_SYNC_PENDING.name(),
                blocking ? "工单状态已更新，座位下架请求已进入补偿队列"
                        : "工单状态已更新，座位恢复请求已进入补偿队列",
                traceId,
                Map.of(
                        "ticketId", outcome.ticketId(),
                        "status", outcome.status().name(),
                        "pendingAction", outcome.downstream().action().name(),
                        "outboxId", outcome.outboxId()));
    }

    /** 仅用于测试与日志断言响应里的状态值。 */
    static DownstreamSyncPendingResponse of(long ticketId, TicketStatus status, String action,
            long outboxId, String traceId) {
        return new DownstreamSyncPendingResponse(ErrorCode.DOWNSTREAM_SYNC_PENDING.name(),
                "工单状态已更新，座位写回请求已进入补偿队列", traceId,
                Map.of("ticketId", ticketId, "status", status.name(), "pendingAction", action,
                        "outboxId", outboxId));
    }
}
