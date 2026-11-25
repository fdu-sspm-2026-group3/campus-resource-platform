package com.fudan.csp.dnotify.api;

import jakarta.servlet.http.HttpServletRequest;

/** Only the wire code differs; status, current-identity checks and write rejection stay intact. */
public final class NotifyErrorProjection {
    private static final String API = "/api/d/notify/v1";
    private NotifyErrorProjection() { }

    public static String code(HttpServletRequest request, String code) {
        if (!"IDENTITY_UNAVAILABLE".equals(code) || currentEndpoint(request)) return code;
        // CHANNEL_UNAVAILABLE means a persisted delivery failure and cannot describe identity rejection.
        return "INTERNAL_ERROR";
    }

    private static boolean currentEndpoint(HttpServletRequest request) {
        String path = request.getRequestURI();
        String context = request.getContextPath();
        if (!context.isEmpty() && path.startsWith(context)) path = path.substring(context.length());
        return path.equals(API + "/inbox") || path.equals(API + "/preferences")
                || path.matches(API + "/inbox/[^/]+/read")
                || path.matches(API + "/messages/[^/]+/attempts");
    }
}
