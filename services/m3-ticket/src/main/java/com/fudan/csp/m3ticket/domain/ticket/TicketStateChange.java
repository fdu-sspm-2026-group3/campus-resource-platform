package com.fudan.csp.m3ticket.domain.ticket;

import java.time.Instant;

/**
 * 一次状态变更的结果（契约 {@code TicketStateChangeResponse}）。
 *
 * <p>改派的 {@code status} 与迁移前相同 —— 这不是 bug：契约规定改派不改变状态，
 * 响应里回填当前状态是为了让调用方不必再查一次。</p>
 *
 * <p>{@code occurredAt} 是<b>首次</b>执行的时间。幂等重放时返回首次值而不是
 * "现在"，否则同一个键两次调用会给出两个时间，调用方无法判断到底哪次生效。</p>
 *
 * @param alreadyProcessed 是否为幂等键重复提交（契约 §3）
 */
public record TicketStateChange(
        long ticketId,
        String ticketNo,
        TicketStatus status,
        Instant occurredAt,
        boolean alreadyProcessed) {
}
