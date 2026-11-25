package com.fudan.csp.dnotify.domain;

/**
 * 本服务错误码（与 contracts/d-notify.v1.yaml 的 ErrorCode 枚举、docs/02 §1.5 同步）。
 *
 * <p>新增错误码必须三处同步：契约、docs/02、本枚举。</p>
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
