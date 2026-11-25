package com.fudan.csp.m3ticket.domain;

import java.util.Map;

public class ManagementException extends TicketException {
    public ManagementException(ErrorCode code, int status, String message) {
        super(code, status, message, Map.of());
    }
}
