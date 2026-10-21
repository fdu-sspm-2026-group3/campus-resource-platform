package com.fudan.csp.dspace.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.web.filter.OncePerRequestFilter;

public class ResponseHeadersFilter extends OncePerRequestFilter {
    private final String version;
    public ResponseHeadersFilter(String version) { this.version = version; }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String trace = request.getHeader("X-Request-Id");
        if (trace == null || trace.isBlank()) trace = UUID.randomUUID().toString();
        request.setAttribute("traceId", trace);
        response.setHeader("X-Request-Id", trace);
        response.setHeader("X-Service-Version", "d-space/" + version);
        chain.doFilter(request, response);
    }
}
