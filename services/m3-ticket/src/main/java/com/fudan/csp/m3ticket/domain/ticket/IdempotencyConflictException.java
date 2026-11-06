package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 同一 {@code Idempotency-Key} 被用于不同请求体：{@code 409 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY}。
 *
 * <p>契约 §3 明确规定这与<b>业务冲突</b>（如 {@code TICKET_ALREADY_RATED}）是两件事：
 * 前者说明客户端重用了键，后者说明业务规则不允许。两者不可互换错误码，
 * 否则调用方无法判断该换键重试还是该停止重试。</p>
 */
public class IdempotencyConflictException extends TicketException {

    public IdempotencyConflictException(String idempotencyKey, String existingTicketNo) {
        super(ErrorCode.IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY, 409,
                "该 Idempotency-Key 已用于另一次请求，请为新请求生成新的键",
                Map.of("idempotencyKey", idempotencyKey, "existingTicketNo", existingTicketNo));
    }
}
