package com.fudan.csp.m2room.application;

/** 本地配置及幂等冲突；HTTP 层将其映射为契约中的 409。 */
public final class SubmissionConflictException extends RuntimeException {
    private final String code;

    private SubmissionConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() { return code; }

    public static SubmissionConflictException missingFlow() {
        return new SubmissionConflictException("APPROVAL_CHAIN_NOT_CONFIGURED", "教室未配置有效的单级审批流程");
    }

    public static SubmissionConflictException differentBody() {
        return new SubmissionConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY", "相同请求键不能用于不同申请");
    }
}
