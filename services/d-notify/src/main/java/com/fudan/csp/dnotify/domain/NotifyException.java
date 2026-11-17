package com.fudan.csp.dnotify.domain;

import java.util.Map;

/**
 * 业务异常：携带契约错误码与 HTTP 状态，由 {@code GlobalExceptionHandler} 统一转换。
 *
 * <p>禁止把 Java 异常栈或 SQL 错误直接返回给调用方（AGENTS.md R-13）。</p>
 */
public class NotifyException extends RuntimeException {

    private final ErrorCode code;
    private final int httpStatus;
    private final transient Map<String, Object> details;

    public NotifyException(ErrorCode code, int httpStatus, String message) {
        this(code, httpStatus, message, Map.of());
    }

    public NotifyException(ErrorCode code, int httpStatus, String message, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
        this.details = details == null ? Map.of() : details;
    }

    public ErrorCode code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public Map<String, Object> details() {
        return details;
    }

    // ---- 常用快捷构造 ----------------------------------------------------

    public static NotifyException templateNotFound(String templateCode) {
        return new NotifyException(ErrorCode.TEMPLATE_NOT_FOUND, 404,
                "模板不存在：" + templateCode, Map.of("templateCode", templateCode));
    }

    /**
     * 模板已停用（GAP-041）：管理端把模板置为 {@code enabled=false} 后，
     * 新消息一律拒绝。错误码与"模板不存在"区分开，否则调用方会把
     * 管理端的主动停用误判为配置错误。
     */
    public static NotifyException templateDisabled(String templateCode) {
        return new NotifyException(ErrorCode.TEMPLATE_DISABLED, 409,
                "模板已停用：" + templateCode, Map.of("templateCode", templateCode));
    }

    public static NotifyException idempotencyConflict(String bizKey) {
        return new NotifyException(ErrorCode.IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY, 409,
                "同一幂等键被用于不同请求体，请检查调用方 bizKey 生成逻辑",
                Map.of("bizKey", bizKey));
    }

    public static NotifyException notCancellable(String messageId, String status) {
        return new NotifyException(ErrorCode.CONFLICT, 409,
                "消息当前状态不可取消：" + status,
                Map.of("messageId", messageId, "status", status));
    }

    public static NotifyException messageNotFound(String messageId) {
        return new NotifyException(ErrorCode.RESOURCE_NOT_FOUND, 404,
                "消息不存在：" + messageId, Map.of("messageId", messageId));
    }

    public static NotifyException templateCodeConflict(String templateCode) {
        return new NotifyException(ErrorCode.CONFLICT, 409,
                "模板码已存在：" + templateCode, Map.of("templateCode", templateCode));
    }
}
