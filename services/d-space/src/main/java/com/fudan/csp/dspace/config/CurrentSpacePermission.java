package com.fudan.csp.dspace.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dspace.domain.ManagementFailure;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.web.client.*;
import org.springframework.web.filter.OncePerRequestFilter;
import com.fudan.csp.dspace.api.ApiError;

/** Only called after local authentication; the live permission check precedes any receipt replay. */
public class CurrentSpacePermission extends OncePerRequestFilter {
    private final RestTemplate http;
    private final String endpoint;
    private final ObjectMapper json;
    public CurrentSpacePermission(String base, ObjectMapper json) {
        this.endpoint = base.replaceAll("/+$", "") + "/authorize"; this.json = json;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000); factory.setReadTimeout(3000);
        http = new RestTemplate(factory);
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/d/space/") || request.getMethod().equals("GET");
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            chain.doFilter(request, response); return;
        }
        long actor;
        try { actor = Long.parseLong(jwt.getSubject()); if (actor <= 0) throw new NumberFormatException(); }
        catch (NumberFormatException e) {
            ApiError.write(json, request, response, 401, "UNAUTHENTICATED", "身份标识无效"); return;
        }
        try {
            var headers = new HttpHeaders(); headers.setBearerAuth(jwt.getTokenValue());
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("X-Request-Id", (String) request.getAttribute("traceId"));
            // Ordinary users query themselves. Service subjects must preserve their signed binding.
            if (jwt.hasClaim("service")) headers.set("X-Caller-Service", jwt.getClaimAsString("service"));
            JsonNode result = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    result = http.postForObject(endpoint, new HttpEntity<>(Map.of("subjectId", actor,
                            "permission", "SPACE_MANAGE"), headers), JsonNode.class); break;
                } catch (RestClientResponseException e) {
                    if (e.getStatusCode().value() == 401 || e.getStatusCode().value() == 403) {
                        ApiError.write(json, request, response, e.getStatusCode().value(),
                                e.getStatusCode().value() == 401 ? "UNAUTHENTICATED" : "FORBIDDEN_MISSING_PERMISSION",
                                "身份或权限已失效"); return;
                    }
                    if (!e.getStatusCode().is5xxServerError() || attempt == 2) throw e;
                } catch (RestClientException e) { if (attempt == 2) throw e; }
            }
            if (result == null || !result.path("allowed").isBoolean()) throw new RestClientException("Invalid authorization");
            if (!result.path("allowed").booleanValue()) {
                ApiError.write(json, request, response, 403, "FORBIDDEN_MISSING_PERMISSION", "当前缺少 SPACE_MANAGE 权限");
                return;
            }
        } catch (RestClientException e) {
            ApiError.write(json, request, response, 503, "UPSTREAM_UNAVAILABLE", "当前权限暂无法确认"); return;
        }
        chain.doFilter(request, response);
    }
}
