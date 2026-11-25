package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;

public record ApiError(String code, String message, String traceId, Map<String, Object> details) {
    public static ApiError of(String code, String message, HttpServletRequest request) {
        // v1's closed enum predates live-authorizer availability; preserve HTTP status and refuse the write.
        if ("UPSTREAM_UNAVAILABLE".equals(code) && request.getRequestURI().startsWith("/api/d/space/v1/"))
            return new ApiError("INTERNAL_ERROR", message, (String) request.getAttribute("traceId"),
                    Map.of("reasonCode", code));
        return new ApiError(code, message, (String) request.getAttribute("traceId"), Map.of());
    }
    public static void write(ObjectMapper json, HttpServletRequest request, HttpServletResponse response,
            int status, String code, String message) throws IOException {
        response.setStatus(status);
        if (status == 401) response.setHeader("WWW-Authenticate", "Bearer");
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        json.writeValue(response.getOutputStream(), of(code, message, request));
    }
}
