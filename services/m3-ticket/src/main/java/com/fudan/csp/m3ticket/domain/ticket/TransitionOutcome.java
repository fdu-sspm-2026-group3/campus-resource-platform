package com.fudan.csp.m3ticket.domain.ticket;

import java.time.Instant;
import java.util.List;

/**
 * 一次迁移的执行结果，直接对应契约 {@code TicketStateChangeResponse}。
 *
 * @param ticketId         工单 ID
 * @param ticketNo         工单编号
 * @param status           迁移后的状态
 * @param occurredAt       本次迁移时间（幂等重放时是<b>首次</b>执行的时间）
 * @param alreadyProcessed 是否为同键重放
 * @param downstream       对 M1 的副作用；无副作用时为 {@code null}
 * @param outboxId         进入补偿队列时的记录 ID；同步成功时为 {@code null}
 */
public record TransitionOutcome(
        long ticketId,
        String ticketNo,
        TicketStatus status,
        Instant occurredAt,
        boolean alreadyProcessed,
        DownstreamEffect downstream,
        Long outboxId) {

    /** 本地已提交、但 M1 写回失败：控制器据此返回 202 而不是 200。 */
    public boolean downstreamPending() {
        return outboxId != null;
    }

    /**
     * 对 M1 的副作用描述。
     *
     * @param action            动作
     * @param applied           是否已成功应用（false 时 {@code outboxId} 必有值）
     * @param affectedSeatCount 下架影响的座位数，来自 M1 响应
     * @param restoredSeatCount 恢复的座位数，来自 M1 响应
     * @param stillBlockedSeats 释放后仍被其他来源阻断的座位
     */
    public record DownstreamEffect(
            DownstreamAction action,
            boolean applied,
            Integer affectedSeatCount,
            Integer restoredSeatCount,
            List<Long> stillBlockedSeats) {
    }
}
