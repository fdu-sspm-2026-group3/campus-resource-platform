package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 同一工单重复评价：{@code 409 TICKET_ALREADY_RATED}（契约 {@code /tickets/{id}/rating}）。
 *
 * <p>与幂等冲突（{@code IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY}）是两个概念：</p>
 * <ul>
 *   <li>本异常：换一个幂等键再评一次 —— 业务上就是不允许（REQ-M3-006）</li>
 *   <li>幂等冲突：同一个键但请求体变了 —— 客户端用错了键</li>
 * </ul>
 *
 * <p>数据库的 {@code uq_ratings_ticket} 是"限一次"的最终保证；
 * 本异常负责把它翻译成契约里的码，避免以 500 漏出。</p>
 */
public class TicketAlreadyRatedException extends TicketException {

    private static final int HTTP_CONFLICT = 409;

    public TicketAlreadyRatedException(long ticketId) {
        super(ErrorCode.TICKET_ALREADY_RATED, HTTP_CONFLICT,
                "该工单已经评价过，不能重复评价", Map.of("ticketId", ticketId));
    }
}
