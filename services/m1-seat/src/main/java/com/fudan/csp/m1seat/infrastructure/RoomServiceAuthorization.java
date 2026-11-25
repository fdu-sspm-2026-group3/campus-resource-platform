package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.api.SearchFailure;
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
public class RoomServiceAuthorization {
    private final String base;
    private final RestTemplate rest;
    public RoomServiceAuthorization(@Value("${m1.d-identity.base-url}") String base) {
        this.base = base.replaceAll("/+$", "");
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(3000); rest = new RestTemplate(factory);
    }

    public void require(String service, Jwt jwt) {
        if (base.isBlank()) throw SearchFailure.upstream();
        long subject;
        try { subject = Long.parseLong(jwt.getSubject()); }
        catch (RuntimeException invalid) { throw denied(); }
        var headers = new HttpHeaders(); headers.setBearerAuth(jwt.getTokenValue());
        headers.set("X-Caller-Service", service);
        headers.set("X-Request-Id", java.util.UUID.randomUUID().toString());
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var result = rest.exchange(base + "/authorize", HttpMethod.POST,
                        new HttpEntity<>(Map.of("subjectId", subject, "permission", "SEAT_STATE_HISTORY_READ"), headers),
                        JsonNode.class).getBody();
                if (result == null || !result.path("allowed").isBoolean() || !result.path("reason").isTextual()
                        || !result.path("matchedRoles").isArray()) throw SearchFailure.upstream();
                if (!result.path("allowed").booleanValue()) throw denied();
                return;
            } catch (RestClientResponseException failure) {
                if (failure.getStatusCode().value() == 401 || failure.getStatusCode().value() == 403) throw denied();
                if (!failure.getStatusCode().is5xxServerError()) throw SearchFailure.upstream();
            } catch (RestClientException failure) {
                // Bounded read retry; tokens/response bodies never enter application logs.
            }
        }
        throw SearchFailure.upstream();
    }

    private SearchFailure denied() {
        return new SearchFailure(403, "FORBIDDEN_MISSING_PERMISSION", "当前服务身份未获授权");
    }
}
