package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.domain.ticket.TicketStateChange;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 状态变更响应（契约 {@code TicketStateChangeResponse}）。
 *
 * <p>{@code downstream} 来自已确认的持久效果；历史未记录和无写回动作显式为null。
 * 仅此nullable属性改变省略规则，其他属性保持原配置。</p>
 *
 * <p>{@code occurredAt} 按业务时区输出带偏移量的时间，与契约示例
 * {@code 2026-10-20T09:10:00+08:00} 一致。</p>
 */
public record TicketStateChangeResponse(
        long ticketId,
        String ticketNo,
        TicketStatus status,
        OffsetDateTime occurredAt,
        @JsonInclude(JsonInclude.Include.ALWAYS) DownstreamEffect downstream,
        boolean alreadyProcessed) {

    static TicketStateChangeResponse from(TicketStateChange change) {
        return new TicketStateChangeResponse(
                change.ticketId(),
                change.ticketNo(),
                change.status(),
                OffsetDateTime.ofInstant(change.occurredAt(), TicketNoPolicy.BUSINESS_ZONE),
                null,
                change.alreadyProcessed());
    }

    static TicketStateChangeResponse from(TransitionOutcome outcome) {
        return new TicketStateChangeResponse(
                outcome.ticketId(),
                outcome.ticketNo(),
                outcome.status(),
                OffsetDateTime.ofInstant(outcome.occurredAt(), TicketNoPolicy.BUSINESS_ZONE),
                outcome.downstream() == null ? null : DownstreamEffect.from(outcome),
                outcome.alreadyProcessed());
    }

    /**
     * 跨模块副作用（契约 {@code DownstreamEffect}）。
     *
     * <p>字段与契约逐字一致：只发 {@code action / applied / affectedSeatCount /
     * stillBlockedSeats / idempotencyKey}。M1 还回了 {@code restoredSeatCount}，
     * 但契约没有这个字段，多发会让生成的客户端类型与契约测试对不上。</p>
     */
    public record DownstreamEffect(
            DownstreamAction action,
            boolean applied,
            Integer affectedSeatCount,
            List<Long> stillBlockedSeats,
            String idempotencyKey) {

        static DownstreamEffect from(TransitionOutcome outcome) {
            TransitionOutcome.DownstreamEffect effect = outcome.downstream();
            return new DownstreamEffect(
                    effect.action(),
                    effect.applied(),
                    effect.affectedSeatCount(),
                    effect.stillBlockedSeats().isEmpty() ? null : effect.stillBlockedSeats(),
                    effect.action().idempotencyKeyFor(outcome.ticketId()));
        }
    }
}
