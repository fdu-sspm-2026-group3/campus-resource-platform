package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.domain.ticket.FaultCategory;
import com.fudan.csp.m3ticket.domain.ticket.ReportedTicket;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import java.time.OffsetDateTime;

/**
 * 上报成功响应（契约 {@code TicketCreatedResponse}）。
 *
 * <p>{@code createdAt} 按业务时区（Asia/Shanghai）输出带偏移量的时间，
 * 与契约示例 {@code 2026-10-20T09:10:00+08:00} 一致，避免调用方自行猜测时区。</p>
 */
public record TicketCreatedResponse(
        long ticketId,
        String ticketNo,
        TicketStatus status,
        long roomId,
        Long seatId,
        FaultCategory category,
        OffsetDateTime createdAt,
        boolean alreadyProcessed) {

    static TicketCreatedResponse from(ReportedTicket ticket) {
        return new TicketCreatedResponse(
                ticket.ticketId(),
                ticket.ticketNo(),
                ticket.status(),
                ticket.roomId(),
                ticket.seatId(),
                ticket.category(),
                OffsetDateTime.ofInstant(ticket.createdAt(), TicketNoPolicy.BUSINESS_ZONE),
                ticket.alreadyProcessed());
    }
}
