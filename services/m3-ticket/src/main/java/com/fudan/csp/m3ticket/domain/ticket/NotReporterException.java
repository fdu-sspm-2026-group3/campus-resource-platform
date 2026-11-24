package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 操作人不是该工单的上报人：{@code 403 FORBIDDEN_MISSING_PERMISSION}。
 *
 * <p>验收、退回、取消、评价都是上报人的权利（契约 {@code x-required-relation: reporter}）。
 * 这里复用已登记的通用 403 码而不是新造 {@code NOT_REPORTER}：
 * 契约 {@code ErrorCode} 枚举没有这一项，凭空引用会让生成的客户端枚举对不上（R-13）。</p>
 */
public class NotReporterException extends TicketException {

    private static final int HTTP_FORBIDDEN = 403;

    public NotReporterException(long ticketId, long operatorId) {
        super(ErrorCode.FORBIDDEN_MISSING_PERMISSION, HTTP_FORBIDDEN,
                "只有上报人本人可以执行该操作",
                Map.of("ticketId", ticketId, "operatorId", operatorId, "requiredRelation", "reporter"));
    }
}
