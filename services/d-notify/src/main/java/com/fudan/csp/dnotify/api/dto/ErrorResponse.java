package com.fudan.csp.dnotify.api.dto;

import java.util.Map;

/**
 * 统一错误响应（AGENTS.md R-13 / 契约 components.schemas.Error）。
 */
public record ErrorResponse(String code, String message, String traceId, Map<String, Object> details) {

    public static ErrorResponse of(String code, String message, String traceId) {
        return new ErrorResponse(code, message, traceId, Map.of());
    }
}
