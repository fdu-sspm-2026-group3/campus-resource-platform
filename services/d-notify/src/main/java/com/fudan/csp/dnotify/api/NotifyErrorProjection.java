package com.fudan.csp.dnotify.api;

import jakarta.servlet.http.HttpServletRequest;

/** 仅适配响应错误码，状态、当前身份校验和写入拒绝保持有效。 */
public final class NotifyErrorProjection {
    private static final String API = "/api/d/notify/v1";
    private NotifyErrorProjection() { }

    public static String code(HttpServletRequest request, String code) {
        if (!"IDENTITY_UNAVAILABLE".equals(code) || currentEndpoint(request)) return code;
        // 渠道失败表示消息已持久化，不能替代身份校验失败。
        return "INTERNAL_ERROR";
    }

    private static boolean currentEndpoint(HttpServletRequest request) {
        String path = request.getRequestURI();
        String context = request.getContextPath();
        if (!context.isEmpty() && path.startsWith(context)) path = path.substring(context.length());
        return path.equals(API + "/inbox") || path.equals(API + "/preferences")
                || path.equals(API + "/delivery-address")
                || path.matches(API + "/inbox/[^/]+/read")
                || path.matches(API + "/messages/[^/]+/attempts");
    }
}
