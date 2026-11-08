package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 工单不存在或已被软删除：{@code 404 RESOURCE_NOT_FOUND}（契约 {@code components.responses.NotFound}）。
 *
 * <p>软删除的工单按"不存在"处理，而不是"存在但不可操作"：调用方没有理由知道
 * 一条被删掉的记录曾经存在过，返回 409 会泄漏"这条工单存在"的事实。</p>
 */
public class TicketNotFoundException extends TicketException {

    private static final int HTTP_NOT_FOUND = 404;

    public TicketNotFoundException(long ticketId) {
        super(ErrorCode.RESOURCE_NOT_FOUND, HTTP_NOT_FOUND,
                "工单不存在：" + ticketId, Map.of("ticketId", ticketId));
    }
}
