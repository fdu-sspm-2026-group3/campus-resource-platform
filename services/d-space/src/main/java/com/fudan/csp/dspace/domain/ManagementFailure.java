package com.fudan.csp.dspace.domain;

public class ManagementFailure extends RuntimeException {
    private final int status;
    private final String code;
    public ManagementFailure(int status, String code) { super(code); this.status = status; this.code = code; }
    public int status() { return status; }
    public String code() { return code; }
}
