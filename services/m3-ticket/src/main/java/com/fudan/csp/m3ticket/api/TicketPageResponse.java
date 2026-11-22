package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.TicketQueryService.PageView;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.SummaryRow;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 工单列表一页（契约 {@code TicketPage}）。
 *
 * <p>{@code total} 是"满足筛选条件的总数"而不是本页条数：前端分页器要用它算页数，
 * 只给 {@code items.size()} 会让第二页之后全部显示成一页。</p>
 */
public record TicketPageResponse(List<TicketSummary> items, int page, int size, long total) {

    static TicketPageResponse from(PageView view) {
        return new TicketPageResponse(view.items().stream().map(TicketSummary::from).toList(),
                view.page(), view.size(), view.total());
    }

    /** 契约 {@code TicketSummary}。 */
    public record TicketSummary(
            long ticketId,
            String ticketNo,
            String status,
            long roomId,
            Long seatId,
            String category,
            String description,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {

        static TicketSummary from(SummaryRow row) {
            return new TicketSummary(row.ticketId(), row.ticketNo(), row.status(), row.roomId(),
                    row.seatId(), row.category(), row.description(),
                    at(row.createdAt()), at(row.updatedAt()));
        }

        private static OffsetDateTime at(Instant instant) {
            return instant == null ? null : OffsetDateTime.ofInstant(instant, TicketNoPolicy.BUSINESS_ZONE);
        }
    }
}
