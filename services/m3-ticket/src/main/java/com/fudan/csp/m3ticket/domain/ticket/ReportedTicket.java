package com.fudan.csp.m3ticket.domain.ticket;

import java.time.Instant;

/**
 * 上报成功后返回给调用方的工单快照（契约 {@code TicketCreatedResponse}）。
 *
 * @param alreadyProcessed 同键同体重放时为 {@code true}：本次没有产生新工单与新流转日志
 */
public record ReportedTicket(
        long ticketId,
        String ticketNo,
        TicketStatus status,
        long roomId,
        Long seatId,
        FaultCategory category,
        Instant createdAt,
        boolean alreadyProcessed) {
}
