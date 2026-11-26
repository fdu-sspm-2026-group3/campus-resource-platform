package com.fudan.csp.dnotify.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dnotify.application.NotifyActor;
import com.fudan.csp.dnotify.config.NotifySecurityConfig;
import com.fudan.csp.dnotify.domain.NotifyException;
import com.fudan.csp.dnotify.infrastructure.NotifyIdentityClient;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

public class NotifyAccessFilter extends OncePerRequestFilter {
    private final NotifyIdentityClient identity;
    private final ObjectMapper json;
    public NotifyAccessFilter(NotifyIdentityClient identity, ObjectMapper json) {
        this.identity = identity; this.json = json;
    }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getRequestURI().startsWith("/api/d/notify/v1/")
                && SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken token) {
            try {
                NotifyActor actor = identity.current(token.getToken(), request.getHeader("X-Caller-Service"),
                        (String) request.getAttribute("traceId"));
                String path = request.getRequestURI();
                boolean write = !"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod());
                if (write && path.contains("/templates") && !actor.admin()) throw NotifyActor.forbidden();
                if ("POST".equals(request.getMethod()) && path.endsWith("/messages") && actor.service() == null)
                    throw NotifyActor.forbidden();
                if ("DELETE".equals(request.getMethod()) && path.contains("/messages/")
                        && !actor.admin() && actor.service() == null) throw NotifyActor.forbidden();
                request.setAttribute("notifyActor", actor);
            } catch (NotifyException failure) {
                NotifySecurityConfig.write(json, request, response, failure.httpStatus(),
                        failure.code().name(), failure.getMessage());
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
