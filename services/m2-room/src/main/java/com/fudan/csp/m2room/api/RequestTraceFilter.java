package com.fudan.csp.m2room.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.web.filter.OncePerRequestFilter;

public final class RequestTraceFilter extends OncePerRequestFilter {
    private final String version;

    public RequestTraceFilter(String version) { this.version = version; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String trace = request.getHeader("X-Request-Id");
        try {
            if (trace == null || !UUID.fromString(trace).toString().equalsIgnoreCase(trace)) {
                trace = UUID.randomUUID().toString();
            }
        } catch (IllegalArgumentException invalid) {
            trace = UUID.randomUUID().toString();
        }
        request.setAttribute("traceId", trace);
        response.setHeader("X-Request-Id", trace);
        response.setHeader("X-Service-Version", "m2-room/" + version);
        chain.doFilter(request, response);
    }
}
