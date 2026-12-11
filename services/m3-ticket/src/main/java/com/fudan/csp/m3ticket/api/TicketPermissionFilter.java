package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.infrastructure.TicketPermissionClient;
import com.fudan.csp.m3ticket.infrastructure.TicketPermissionClient.Decision;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

public class TicketPermissionFilter extends OncePerRequestFilter {
    private final TicketPermissionClient permissions;
    private final ObjectMapper json;
    public TicketPermissionFilter(TicketPermissionClient permissions, ObjectMapper json) {
        this.permissions = permissions; this.json = json;
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/m3/v1/");
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken auth)) {
            ApiError.write(json, request, response, 401, "UNAUTHENTICATED", "请先登录"); return;
        }
        String path = request.getRequestURI();
        String trace = (String) request.getAttribute("traceId");
        boolean read = "GET".equals(request.getMethod());
        boolean management = path.contains("/repairers") || path.contains("/audit-outbox")
                || path.contains("/outbox");
        Decision decision;
        if (read && path.endsWith("/start-impact")) {
            decision = permissions.authorize(auth.getToken(), "TICKET_REPAIR", trace);
        } else if (read) {
            Decision admin = permissions.authorize(auth.getToken(), "TICKET_MANAGE", trace);
            request.setAttribute("ticketAdmin", admin == Decision.ALLOW);
            decision = admin == Decision.DENY && !management
                    ? permissions.authorize(auth.getToken(), path.endsWith("/candidates") ? "TICKET_DISPATCH" : "TICKET_READ", trace) : admin;
        } else {
            String permission = management ? "TICKET_MANAGE"
                    : path.endsWith(":dispatch") || path.endsWith(":auto-dispatch") ? "TICKET_DISPATCH"
                    : path.endsWith(":start") || path.endsWith(":complete") ? "TICKET_REPAIR" : "TICKET_REPORT";
            decision = permissions.authorize(auth.getToken(), permission, trace);
        }
        switch (decision) {
            case ALLOW -> chain.doFilter(request, response);
            case DENY -> {
                response.setStatus(403);
                response.setContentType("application/json");
                response.setCharacterEncoding("UTF-8");
                var details = path.endsWith("/outbox")
                        ? java.util.Map.<String, Object>of("requiredPermission", "TICKET_MANAGE", "operation", "listOutbox")
                        : java.util.Map.<String, Object>of();
                json.writeValue(response.getOutputStream(), ApiError.of(
                        "FORBIDDEN_MISSING_PERMISSION", "缺少工单操作权限", request, details));
            }
            case UNAUTHENTICATED -> ApiError.write(json, request, response, 401, "UNAUTHENTICATED", "登录身份已失效");
            case UNAVAILABLE -> ApiError.write(json, request, response, 503, "UPSTREAM_UNAVAILABLE", "当前权限暂无法确认");
        }
    }
}
