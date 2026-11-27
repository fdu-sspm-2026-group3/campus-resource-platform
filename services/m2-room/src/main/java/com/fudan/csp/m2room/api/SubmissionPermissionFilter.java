package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.IdentityAuthorizationClient;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

public final class SubmissionPermissionFilter extends OncePerRequestFilter {
    private final IdentityAuthorizationClient identity;
    private final ObjectMapper json;

    public SubmissionPermissionFilter(IdentityAuthorizationClient identity, ObjectMapper json) {
        this.identity = identity;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod())
                || !java.util.Set.of("/api/m2/v1/room-bookings", "/api/m2/v2/room-bookings").contains(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()) {
            SecurityError.write(json, request, response, 401, "UNAUTHENTICATED", "请先登录");
            return;
        }
        var decision = identity.authorize(jwt.getToken(), "ROOM_BOOKING_SUBMIT",
                (String) request.getAttribute("traceId"));
        switch (decision) {
            case ALLOW -> chain.doFilter(request, response);
            case DENY -> SecurityError.write(json, request, response, 403,
                    "FORBIDDEN_MISSING_PERMISSION", "没有提交教室申请的权限");
            case UNAUTHENTICATED -> SecurityError.write(json, request, response, 401,
                    "UNAUTHENTICATED", "登录身份已失效");
            case UNAVAILABLE -> SecurityError.write(json, request, response, 503,
                    "UPSTREAM_UNAVAILABLE", "暂时无法确认提交权限，请稍后重试");
        }
    }
}
