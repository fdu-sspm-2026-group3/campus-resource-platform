package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.domain.ticket.TicketStateChange;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import java.time.OffsetDateTime;

/**
 * 状态变更响应（契约 {@code TicketStateChangeResponse}）。
 *
 * <p>{@code downstream} 在本块恒为"无"（派单不写回 M1），因此不下发该字段 ——
 * 契约里它是可空的可选字段，省略比下发 {@code null} 更不容易被前端当成"有副作用但没生效"。
 * 真正的写回（{@code BLOCK_ROOM} / {@code RELEASE_ROOM}）在开工与验收块返回。</p>
 *
 * <p>{@code occurredAt} 按业务时区输出带偏移量的时间，与契约示例
 * {@code 2026-10-20T09:10:00+08:00} 一致。</p>
 */
public record TicketStateChangeResponse(
        long ticketId,
        String ticketNo,
        TicketStatus status,
        OffsetDateTime occurredAt,
        boolean alreadyProcessed) {

    static TicketStateChangeResponse from(TicketStateChange change) {
        return new TicketStateChangeResponse(
                change.ticketId(),
                change.ticketNo(),
                change.status(),
                OffsetDateTime.ofInstant(change.occurredAt(), TicketNoPolicy.BUSINESS_ZONE),
                change.alreadyProcessed());
    }
}
