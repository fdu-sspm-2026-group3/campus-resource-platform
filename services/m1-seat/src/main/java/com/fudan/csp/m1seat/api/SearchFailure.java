package com.fudan.csp.m1seat.api;

public final class SearchFailure extends RuntimeException {
    private final int status;
    private final String code;
    public SearchFailure(int status, String code, String message) { super(message); this.status=status; this.code=code; }
    public int status() { return status; }
    public String code() { return code; }
    public static SearchFailure upstream() { return new SearchFailure(503,"UPSTREAM_UNAVAILABLE","空间数据暂不可用或不完整"); }
}
