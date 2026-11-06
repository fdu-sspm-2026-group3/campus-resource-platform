package com.fudan.csp.m3ticket.domain;

import java.util.Map;

/**
 * 入参不合法：{@code 400 INVALID_ARGUMENT}（契约 {@code components.responses.BadRequest}）。
 *
 * <p>用于 Bean Validation 覆盖不到的跨字段或请求头约束，例如缺失
 * {@code Idempotency-Key}。字段级约束由注解在接口层直接拒绝。</p>
 */
public class InvalidArgumentException extends TicketException {

    public InvalidArgumentException(String message) {
        this(message, Map.of());
    }

    public InvalidArgumentException(String message, Map<String, Object> details) {
        super(ErrorCode.INVALID_ARGUMENT, 400, message, details);
    }
}
