package com.fudan.csp.m3ticket.domain;

/**
 * 本服务错误码。
 *
 * <p>唯一真源是 {@code contracts/m3-ticket.v1.yaml} 的 {@code components.schemas.ErrorCode}
 * （AGENTS.md R-13）。新增错误码必须同改：契约、{@code docs/02} §1.5、本枚举。</p>
 */
public enum ErrorCode {

    // ---- 通用 ----
    INVALID_ARGUMENT,
    UNAUTHENTICATED,
    FORBIDDEN_MISSING_PERMISSION,
    RESOURCE_NOT_FOUND,
    CONFLICT,
    IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY,
    UPSTREAM_UNAVAILABLE,
    INTERNAL_ERROR,

    // ---- M3 专用 ----
    /** 表外流转，`409`，状态保持不变。 */
    ILLEGAL_STATE_TRANSITION,
    /** 非被派维修人员操作，`403`。 */
    NOT_ASSIGNEE,
    /** 重复评价，`409`（业务冲突，区别于幂等冲突）。 */
    TICKET_ALREADY_RATED,
    /** 完工/退回缺少维修说明，`400`。 */
    REPAIR_NOTE_REQUIRED,
    /** 本地成功但对 M1 写回失败，`202`，已进 outbox。 */
    DOWNSTREAM_SYNC_PENDING
}
