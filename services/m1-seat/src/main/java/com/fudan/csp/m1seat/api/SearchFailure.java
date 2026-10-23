package com.fudan.csp.m1seat.api;

public final class SearchFailure extends RuntimeException {
    private final int status;
    private final String code;
    private final java.util.Map<String,Object> details;
    public SearchFailure(int status, String code, String message) { this(status,code,message,java.util.Map.of()); }
    public SearchFailure(int status,String code,String message,java.util.Map<String,Object> details) {
        super(message); this.status=status; this.code=code; this.details=java.util.Map.copyOf(details);
    }
    public java.util.Map<String,Object> details() { return details; }
    public int status() { return status; }
    public String code() { return code; }
    public static SearchFailure upstream() { return new SearchFailure(503,"UPSTREAM_UNAVAILABLE","依赖数据暂不可用或不完整"); }
}
