package com.fudan.csp.dnotify.api;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 请求开始即设置追踪和版本头，使认证失败、参数错误及正常响应遵守同一约定。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ResponseHeadersFilter extends OncePerRequestFilter {

    private static final Pattern UUID_FORMAT = Pattern.compile(
            "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private final String version;

    public ResponseHeadersFilter(BuildProperties build) {
        this.version = "d-notify/" + build.getVersion();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String trace = request.getHeader("X-Request-Id");
        if (trace == null || !UUID_FORMAT.matcher(trace).matches()) {
            trace = UUID.randomUUID().toString();
        }
        request.setAttribute("traceId", trace);
        response.setHeader("X-Request-Id", trace);
        response.setHeader("X-Service-Version", version);
        String previous = MDC.get("traceId");
        MDC.put("traceId", trace);
        try {
            chain.doFilter(request, response);
        } finally {
            if (previous == null) MDC.remove("traceId");
            else MDC.put("traceId", previous);
        }
    }
}
