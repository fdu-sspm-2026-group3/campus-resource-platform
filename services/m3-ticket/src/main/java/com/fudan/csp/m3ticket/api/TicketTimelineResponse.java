package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.TicketQueryService.TimelineView;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.TimelineRow;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 流转时间线（契约 {@code TicketTimeline}，REQ-M3-009）。
 *
 * <p>按发生顺序返回<b>全部</b>记录，不做分页：一张工单的迁移次数是个位数，
 * 分页只会让前端多写一套翻页逻辑，还容易漏掉首条 REPORT。</p>
 */
public record TicketTimelineResponse(long ticketId, String ticketNo, String currentStatus,
        List<Record> records) {

    static TicketTimelineResponse from(TimelineView view) {
        return new TicketTimelineResponse(view.ticketId(), view.ticketNo(), view.status(),
                view.records().stream().map(Record::from).toList());
    }

    /**
     * 一条流转记录（契约 {@code TimelineRecord}）。
     *
     * <p>{@code fromStatus} 为 {@code null} 只出现在首条 REPORT：
     * 契约用 {@code oneOf [TicketStatus, null]} 表达，不是"未知状态"。</p>
     */
    public record Record(
            OffsetDateTime occurredAt,
            String fromStatus,
            String toStatus,
            String action,
            String source,
            Long operatorId,
            String note) {

        static Record from(TimelineRow row) {
            return new Record(
                    OffsetDateTime.ofInstant(row.occurredAt(), TicketNoPolicy.BUSINESS_ZONE),
                    row.fromStatus(), row.toStatus(), row.action(), row.source(), row.operatorId(),
                    row.note());
        }
    }
}
