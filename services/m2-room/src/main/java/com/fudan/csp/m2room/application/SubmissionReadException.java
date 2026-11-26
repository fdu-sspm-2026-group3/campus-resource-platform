package com.fudan.csp.m2room.application;

/** 上游异常只携带 M2 的稳定错误语义，不传播响应体、凭证或底层异常。 */
public final class SubmissionReadException extends RuntimeException {
    private final int status;
    private final String code;

    private SubmissionReadException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }

    public static SubmissionReadException unavailable() {
        return new SubmissionReadException(503, "UPSTREAM_UNAVAILABLE", "无法完成教室、时长配置或冲突校验，请稍后重试");
    }

    public static SubmissionReadException roomNotFound() {
        return new SubmissionReadException(404, "RESOURCE_NOT_FOUND", "教室不存在");
    }

    public static SubmissionReadException roomConflict() {
        return new SubmissionReadException(409, "ROOM_TIME_CONFLICT", "该教室在申请时段不可预约");
    }
}
