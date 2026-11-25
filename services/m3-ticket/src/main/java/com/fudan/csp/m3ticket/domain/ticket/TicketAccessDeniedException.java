package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 非相关方查看工单：{@code 403 FORBIDDEN_MISSING_PERMISSION}（契约 {@code getTicket}）。
 *
 * <p>契约明确要求"不返回 404，避免掩盖存在性"：调用方已经知道这个 ID 存在
 * （否则上一句就会拿到 404），这里要表达的是"它不归你看"。</p>
 */
public class TicketAccessDeniedException extends TicketException {

    private static final int HTTP_FORBIDDEN = 403;

    public TicketAccessDeniedException(long ticketId, long viewerId) {
        super(ErrorCode.FORBIDDEN_MISSING_PERMISSION, HTTP_FORBIDDEN,
                "只有上报人、被派维修人员或管理员可以查看该工单",
                Map.of("ticketId", ticketId, "viewerId", viewerId, "requiredRelation", "reporter|assignee"));
    }
}
