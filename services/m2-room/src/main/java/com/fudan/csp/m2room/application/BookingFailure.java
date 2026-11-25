package com.fudan.csp.m2room.application;

public final class BookingFailure extends RuntimeException {
    private final int status;
    private final String code;

    public BookingFailure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }
    public static BookingFailure invalid() {
        return new BookingFailure(400, "INVALID_ARGUMENT", "请检查申请参数、整点和时长");
    }
    public static BookingFailure upstream() {
        return new BookingFailure(503, "UPSTREAM_UNAVAILABLE", "必要校验暂不可用，请稍后重试");
    }
    public static BookingFailure noFlow() {
        return new BookingFailure(409, "APPROVAL_CHAIN_NOT_CONFIGURED", "该教室尚未配置有效审批流程");
    }
    public static BookingFailure reused() {
        return new BookingFailure(409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY", "请求键已经用于其他申请内容");
    }
}
