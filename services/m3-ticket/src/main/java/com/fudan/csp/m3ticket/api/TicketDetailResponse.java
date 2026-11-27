package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.TicketQueryService.DetailView;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.DetailRow;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 工单详情（契约 {@code TicketDetail}）。
 *
 * <p>两处刻意的"缺席"：</p>
 * <ul>
 *   <li>{@code contactPhoneMasked} 而不是原始号码 —— R-07 要求个人数据出参脱敏</li>
 *   <li>{@code reporterName} / {@code assigneeName} 暂不下发：本服务不持有用户姓名，
 *       解析姓名要调 d-identity {@code /me}，那是 REQ-X-006 的活。
 *       下发 {@code null} 会让前端显示"（未知）"，不如按可选字段省略</li>
 * </ul>
 */
public record TicketDetailResponse(
        long ticketId,
        String ticketNo,
        String status,
        long roomId,
        Long seatId,
        String category,
        String description,
        List<String> images,
        long reporterId,
        String contactPhoneMasked,
        Long assigneeId,
        String repairNote,
        boolean roomBlockActive,
        OffsetDateTime createdAt,
        OffsetDateTime dispatchedAt,
        OffsetDateTime startedAt,
        OffsetDateTime completedAt,
        OffsetDateTime acceptedAt,
        OffsetDateTime cancelledAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        RatingResponse.Rating rating) {

    static TicketDetailResponse from(DetailView view) {
        DetailRow row = view.row();
        return new TicketDetailResponse(
                row.ticketId(), row.ticketNo(), row.status(), row.roomId(), row.seatId(),
                row.category(), row.description(), row.images(), row.reporterId(), view.maskedPhone(),
                row.assigneeId(), row.repairNote(), row.roomBlockActive(),
                at(row.createdAt()), at(row.dispatchedAt()), at(row.startedAt()),
                at(row.completedAt()), at(row.acceptedAt()), at(row.cancelledAt()),
                view.rating() == null ? null : new RatingResponse.Rating(view.rating().score(),
                        view.rating().comment(), at(view.rating().createdAt())));
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, TicketNoPolicy.BUSINESS_ZONE);
    }
}
