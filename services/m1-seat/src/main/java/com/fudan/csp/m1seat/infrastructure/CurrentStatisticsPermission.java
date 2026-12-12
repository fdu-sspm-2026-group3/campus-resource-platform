package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.api.SearchFailure;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;

/** 工作台的敏感操作按身份服务中的当前权限校验。 */
@Component
public class CurrentStatisticsPermission {
    private final RestTemplate http;
    private final String endpoint;
    public CurrentStatisticsPermission(@Value("${m1.d-identity.base-url}") String base) {
        endpoint = base.replaceAll("/+$", "") + "/authorize";
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000); factory.setReadTimeout(3000);
        http = new RestTemplate(factory);
    }
    public void require(Jwt jwt, String trace) {
        require(jwt, trace, "STATISTICS_READ");
    }
    public void require(Jwt jwt, String trace, String permission) {
        long subject;
        try {
            subject = Long.parseLong(jwt.getSubject());
            if (subject < 1) throw new NumberFormatException();
        } catch (RuntimeException invalid) {
            throw new SearchFailure(401, "UNAUTHENTICATED", "身份标识无效");
        }
        var headers = new HttpHeaders();
        headers.setBearerAuth(jwt.getTokenValue()); headers.set("X-Request-Id", trace);
        String service = jwt.getClaimAsString("service");
        if (service != null) headers.set("X-Caller-Service", service);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                JsonNode decision = http.postForObject(endpoint,
                        new HttpEntity<>(Map.of("subjectId", subject, "permission", permission), headers),
                        JsonNode.class);
                if (decision == null || !decision.path("allowed").isBoolean()
                        || !decision.path("reason").isTextual() || decision.path("reason").asText().isBlank()
                        || !decision.path("matchedRoles").isArray()) throw SearchFailure.upstream();
                for (JsonNode role : decision.path("matchedRoles")) {
                    if (!role.isTextual()) throw SearchFailure.upstream();
                }
                if (!decision.path("allowed").booleanValue()) {
                    throw new SearchFailure(403, "FORBIDDEN_MISSING_PERMISSION", "当前账号没有此操作权限");
                }
                return;
            } catch (RestClientResponseException failure) {
                int status = failure.getStatusCode().value();
                if (status == 401 || status == 403) {
                    throw new SearchFailure(status, status == 401 ? "UNAUTHENTICATED" : "FORBIDDEN_MISSING_PERMISSION",
                            "身份或权限已失效");
                }
                if (!failure.getStatusCode().is5xxServerError() || attempt == 2) throw SearchFailure.upstream();
            } catch (RestClientException failure) {
                if (attempt == 2) throw SearchFailure.upstream();
            }
        }
        throw SearchFailure.upstream();
    }
}
