package com.fudan.csp.m1seat.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.UUID;
import org.springframework.web.filter.OncePerRequestFilter;

public class ResponseHeadersFilter extends OncePerRequestFilter {
    private final String version;
    public ResponseHeadersFilter(String version) { this.version=version; }
    @Override protected void doFilterInternal(HttpServletRequest r,HttpServletResponse s,FilterChain chain)
            throws ServletException,IOException {
        String trace=r.getHeader("X-Request-Id");
        if(trace==null || trace.isBlank()) trace=UUID.randomUUID().toString();
        r.setAttribute("traceId",trace); s.setHeader("X-Request-Id",trace);
        s.setHeader("X-Service-Version","m1-seat/"+version); chain.doFilter(r,s);
    }
}
