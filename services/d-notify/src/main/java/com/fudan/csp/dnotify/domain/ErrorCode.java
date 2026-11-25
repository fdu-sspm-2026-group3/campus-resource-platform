package com.fudan.csp.dnotify.domain;

/**
 * 本服务内部错误码；旧 API 的 ErrorCode 冻结，新端点使用 CurrentErrorCode。
 * 响应投影在 API 层处理，不能据错误码放宽当前身份或来源校验。
 */
public enum ErrorCode {
    INVALID_ARGUMENT,
    UNAUTHENTICATED,
    FORBIDDEN_MISSING_PERMISSION,
    RESOURCE_NOT_FOUND,
    CONFLICT,
    IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY,
    TEMPLATE_NOT_FOUND,
    TEMPLATE_VARIABLE_MISSING,
    TEMPLATE_DISABLED,
    CHANNEL_UNAVAILABLE,
    IDENTITY_UNAVAILABLE,
    INTERNAL_ERROR
}
