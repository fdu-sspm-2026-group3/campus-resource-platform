package com.fudan.csp.dnotify.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.dnotify.application.NotifyActor;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;

@Component
public class NotifyIdentityClient {
    private final RestTemplate rest;
    private final String base;
    public NotifyIdentityClient(@Value("${notify.identity.base-url}") String base) {
        this.base = base.replaceAll("/+$", "");
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(3000); rest = new RestTemplate(factory);
    }

    public NotifyActor current(Jwt jwt, String caller, String trace) {
        long user = Long.parseLong(jwt.getSubject());
        Object claim = jwt.getClaims().get("service");
        if (claim != null && !(claim instanceof String)) throw NotifyActor.forbidden();
        String service = (String) claim;
        var headers = new HttpHeaders(); headers.setBearerAuth(jwt.getTokenValue());
        headers.set("X-Request-Id", trace);
        if (service != null) {
            if (!java.util.Set.of("m1-seat", "m2-room", "m3-ticket").contains(service)
                    || !service.equals(caller)) throw NotifyActor.forbidden();
            headers.set("X-Caller-Service", service);
            JsonNode decision = fetch(HttpMethod.POST, "/authorize", headers,
                    Map.of("subjectId", user, "permission", "AUDIT_SUBMIT"));
            if (!decision.path("allowed").isBoolean() || !decision.path("reason").isTextual()
                    || !decision.path("matchedRoles").isArray()) throw unavailable();
            if (!decision.path("allowed").booleanValue()) throw NotifyActor.forbidden();
            return new NotifyActor(user, service, false);
        }
        JsonNode profile = fetch(HttpMethod.GET, "/me", headers, null);
        if (!profile.path("id").isIntegralNumber() || profile.path("id").longValue() != user
                || !profile.path("permissions").isArray()) throw unavailable();
        boolean admin = false;
        for (JsonNode permission : profile.path("permissions")) {
            if (!permission.isTextual()) throw unavailable();
            if ("NOTIFY_ADMIN".equals(permission.textValue())) admin = true;
        }
        return new NotifyActor(user, null, admin);
    }

    private JsonNode fetch(HttpMethod method, String path, HttpHeaders headers, Object body) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var result = rest.exchange(base + path, method, new HttpEntity<>(body, headers), JsonNode.class);
                if (result.getStatusCode().value() == 200 && result.getBody() != null) return result.getBody();
                throw unavailable();
            } catch (RestClientResponseException failure) {
                int status = failure.getStatusCode().value();
                if (status == 401) throw new NotifyException(ErrorCode.UNAUTHENTICATED, 401, "身份认证失败");
                if (status == 403) throw NotifyActor.forbidden();
                if (!failure.getStatusCode().is5xxServerError()) throw unavailable();
            } catch (RestClientException failure) {
                // Upstream errors may contain personal data or credentials; do not log their body.
            }
        }
        throw unavailable();
    }
    private static NotifyException unavailable() {
        return new NotifyException(ErrorCode.IDENTITY_UNAVAILABLE, 503, "身份服务暂不可用");
    }
}
