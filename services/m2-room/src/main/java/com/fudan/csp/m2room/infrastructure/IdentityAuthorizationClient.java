package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@Component
public class IdentityAuthorizationClient {
    public enum Decision { ALLOW, DENY, UNAUTHENTICATED, UNAVAILABLE }
    private final RestTemplate rest;
    private final String base;

    public IdentityAuthorizationClient(@Value("${csp.identity.base-url}") String base,
            @Value("${csp.identity.connect-timeout-ms}") int connectTimeout,
            @Value("${csp.identity.read-timeout-ms}") int readTimeout) {
        this.base = base.replaceAll("/+$", "");
        if (connectTimeout <= 0 || readTimeout <= 0) throw new IllegalArgumentException("Timeouts must be positive");
        // 保留 POST 的 401 响应供调用方处理，不让旧 URLConnection 的自动认证重试吞掉它。
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeout)).build());
        factory.setReadTimeout(readTimeout);
        rest = new RestTemplate(factory);
    }

    public Decision authorize(Jwt jwt, String permission, String trace) {
        return authorizeSubject(jwt.getTokenValue(), Long.parseLong(jwt.getSubject()), permission, trace);
    }

    public Decision authorizeSubject(String token, long subject, String permission, String trace) {
        if (base.isBlank()) return Decision.UNAVAILABLE;
        if (token == null || token.isBlank()) return Decision.UNAVAILABLE;
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Caller-Service", "m2-room");
        headers.set("X-Request-Id", trace);
        var body = Map.of("subjectId", subject, "permission", permission);
        // authorize 是只读判定；只对连接故障和 5xx 重试，不能将此策略套用到业务写操作。
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var response = rest.exchange(base + "/authorize", HttpMethod.POST,
                        new HttpEntity<>(body, headers), JsonNode.class);
                JsonNode value = response.getBody();
                if (response.getStatusCode() != HttpStatus.OK || value == null
                        || !value.path("allowed").isBoolean() || !value.path("reason").isTextual()
                        || !value.path("matchedRoles").isArray()) return Decision.UNAVAILABLE;
                for (JsonNode role : value.path("matchedRoles")) {
                    if (!role.isTextual()) return Decision.UNAVAILABLE;
                }
                return value.path("allowed").booleanValue() ? Decision.ALLOW : Decision.DENY;
            } catch (RestClientResponseException failure) {
                if (failure.getStatusCode().value() == 401) return Decision.UNAUTHENTICATED;
                if (failure.getStatusCode().value() == 403) return Decision.DENY;
                if (!failure.getStatusCode().is5xxServerError()) return Decision.UNAVAILABLE;
            } catch (RestClientException failure) {
                // 不记录异常文本，避免 HTTP 响应体或凭证进入业务日志。
            }
        }
        return Decision.UNAVAILABLE;
    }
}
