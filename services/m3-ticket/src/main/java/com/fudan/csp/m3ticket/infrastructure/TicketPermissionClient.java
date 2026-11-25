package com.fudan.csp.m3ticket.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@Component
public class TicketPermissionClient {
    public enum Decision { ALLOW, DENY, UNAUTHENTICATED, UNAVAILABLE }
    private final RestTemplate rest;
    private final String base;
    public TicketPermissionClient(@Value("${m3.identity.base-url:}") String base) {
        this.base = base.replaceAll("/+$", "");
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(3000); rest = new RestTemplate(factory);
    }
    public Decision authorize(Jwt jwt, String permission, String trace) {
        long subject;
        try { subject = Long.parseLong(jwt.getSubject()); }
        catch (RuntimeException invalid) { return Decision.UNAUTHENTICATED; }
        if (subject < 1) return Decision.UNAUTHENTICATED;
        return authorizeSubject(jwt.getTokenValue(), subject, permission, trace);
    }
    public Decision authorizeSubject(String token, long subject, String permission, String trace) {
        if (base.isBlank() || token == null || token.isBlank()) return Decision.UNAVAILABLE;
        if (subject < 1) return Decision.DENY;
        var headers = new HttpHeaders(); headers.setBearerAuth(token);
        headers.set("X-Caller-Service", "m3-ticket"); headers.set("X-Request-Id", trace);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                JsonNode body = rest.exchange(base + "/authorize", HttpMethod.POST,
                        new HttpEntity<>(Map.of("subjectId", subject, "permission", permission), headers),
                        JsonNode.class).getBody();
                if (body == null || !body.path("allowed").isBoolean() || !body.path("reason").isTextual()
                        || !body.path("matchedRoles").isArray()) return Decision.UNAVAILABLE;
                return body.path("allowed").booleanValue() ? Decision.ALLOW : Decision.DENY;
            } catch (RestClientResponseException failure) {
                if (failure.getStatusCode().value() == 401) return Decision.UNAUTHENTICATED;
                if (failure.getStatusCode().value() == 403) return Decision.DENY;
                if (!failure.getStatusCode().is5xxServerError()) return Decision.UNAVAILABLE;
            } catch (RestClientException failure) {
                // Never log authorization tokens or upstream response bodies.
            }
        }
        return Decision.UNAVAILABLE;
    }
}
