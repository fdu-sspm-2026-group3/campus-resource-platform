package com.fudan.csp.didentity.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.web.filter.OncePerRequestFilter;

/** 回传 X-Request-Id 与 X-Service-Version（docs/02 §1.3 / R-32）。 */
public class ResponseHeadersFilter extends OncePerRequestFilter {

    private final String version;

    public ResponseHeadersFilter(String version) {
        this.version = version;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String trace = request.getHeader("X-Request-Id");
        // The gateway may supply a hex request id; errors still promise a UUID in the contract.
        if (trace == null || !trace.matches(
                "[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}")) {
            trace = UUID.randomUUID().toString();
        }
        request.setAttribute("traceId", trace);
        response.setHeader("X-Request-Id", trace);
        response.setHeader("X-Service-Version", "d-identity/" + version);
        chain.doFilter(request, response);
    }
}
