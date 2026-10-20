package com.fudan.csp.m3ticket.domain;

import java.util.Map;

/**
 * 业务异常基类：携带契约错误码与 HTTP 状态，由 {@code GlobalExceptionHandler} 统一转换成
 * R-13 规定的 {@code { code, message, traceId, details }} 结构。
 *
 * <p>禁止把 Java 异常栈或 SQL 错误直接返回给调用方（R-13）。</p>
 */
public class TicketException extends RuntimeException {

    private final ErrorCode code;
    private final int httpStatus;
    private final transient Map<String, Object> details;

    protected TicketException(ErrorCode code, int httpStatus, String message, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    /** 错误码枚举，供服务端按码分支。 */
    public ErrorCode code() {
        return code;
    }

    /**
     * 契约错误码的<b>字符串形式</b>，直接写入响应体 {@code code} 字段。
     *
     * <p>与 {@link #code()} 并存是有意的：对外序列化要字符串（R-13），
     * 对内判断要枚举（避免字符串拼写错误）。</p>
     */
    public String getCode() {
        return code.name();
    }

    public int httpStatus() {
        return httpStatus;
    }

    public Map<String, Object> details() {
        return details;
    }
}
