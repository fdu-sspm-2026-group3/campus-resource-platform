package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.OutboxQueryService.OutboxView;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository.PendingRow;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 待补偿列表（契约 {@code OutboxPage}）。
 *
 * <p>{@code status} / {@code action} 以字符串原样输出而不是枚举对象：
 * 前者是筛选条件（客户端拿来再查询），后者是契约里冻结的枚举值，
 * 序列化成 JSON 时都不该受 Java 侧枚举重构影响。</p>
 */
public record OutboxPageResponse(List<OutboxEntry> items, long total) {

    static OutboxPageResponse from(OutboxView view) {
        return new OutboxPageResponse(view.items().stream().map(OutboxEntry::from).toList(),
                view.total());
    }

    /** 契约 {@code OutboxEntry}。 */
    public record OutboxEntry(
            long outboxId,
            long ticketId,
            String ticketNo,
            String action,
            String status,
            int attempts,
            OffsetDateTime nextRetryAt,
            String lastError,
            Long recipientId,
            OffsetDateTime createdAt,
            OffsetDateTime sentAt) {

        static OutboxEntry from(PendingRow row) {
            return new OutboxEntry(row.outboxId(), row.ticketId(), row.ticketNo(),
                    row.action().name(), row.status(), row.attempts(),
                    at(row.nextRetryAt()), row.lastError(), row.recipientId(),
                    at(row.createdAt()), at(row.sentAt()));
        }

        private static OffsetDateTime at(Instant instant) {
            return instant == null ? null : OffsetDateTime.ofInstant(instant, TicketNoPolicy.BUSINESS_ZONE);
        }
    }
}
