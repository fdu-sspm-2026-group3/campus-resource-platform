package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;

/**
 * 统一错误响应体（契约 {@code components.schemas.Error}，AGENTS.md R-13）。
 *
 * <p>只暴露错误码与可读信息：堆栈、SQL、内部类名一律不出现在响应里。
 * {@code traceId} 从请求属性取，取不到时按 {@code non_null} 配置省略。</p>
 */
public record ApiError(String code, String message, String traceId, Map<String, Object> details) {

    public static ApiError of(String code, String message, HttpServletRequest request,
            Map<String, Object> details) {
        Object traceId = request == null ? null : request.getAttribute("traceId");
        return new ApiError(code, message, traceId == null ? null : traceId.toString(), details);
    }

    /** 供安全过滤器在 MVC 之外直接写响应使用（401/403 不会经过 {@code @RestControllerAdvice}）。 */
    public static void write(ObjectMapper json, HttpServletRequest request, HttpServletResponse response,
            int status, String code, String message) throws IOException {
        response.setStatus(status);
        if (status == 401) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        json.writeValue(response.getOutputStream(), of(code, message, request, Map.of()));
    }
}
