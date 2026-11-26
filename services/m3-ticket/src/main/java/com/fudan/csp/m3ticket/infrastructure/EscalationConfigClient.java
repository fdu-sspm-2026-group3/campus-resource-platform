package com.fudan.csp.m3ticket.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

/** Live service proof and monotonic per-key snapshots; no Identity RBAC is interpreted locally. */
@Component
public class EscalationConfigClient implements InfoContributor {
    private final String base;
    private final String token;
    private final JwtDecoder decoder;
    private final TicketPermissionClient permissions;
    private final RestTemplate http;
    private Snapshot current;

    public EscalationConfigClient(@Value("${m3.identity.base-url:}") String base,
            @Value("${m3.identity.service-token:}") String token, JwtDecoder decoder,
            TicketPermissionClient permissions,
            @Value("${m3.escalation.dispatch-timeout:30m}") Duration dispatch,
            @Value("${m3.escalation.repair-timeout:4h}") Duration repair) {
        this.base = base.replaceAll("/+$", ""); this.token = token;
        this.decoder = decoder; this.permissions = permissions;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(3000); http = new RestTemplate(factory);
        current = new Snapshot(new Threshold(dispatch, null, "DEPLOYMENT", true),
                new Threshold(repair, null, "DEPLOYMENT", true));
    }

    public synchronized Snapshot refresh() {
        String trace = UUID.randomUUID().toString();
        boolean trusted = false;
        if (!base.isBlank() && !token.isBlank()) {
            try {
                var jwt = decoder.decode(token);
                long subject = Long.parseLong(jwt.getSubject());
                trusted = subject > 0 && "m3-ticket".equals(jwt.getClaimAsString("service"))
                        && permissions.authorize(jwt, "AUDIT_SUBMIT", trace) == TicketPermissionClient.Decision.ALLOW;
            } catch (RuntimeException invalid) {
                // Neither credentials nor upstream bodies enter logs or observability output.
            }
        }
        if (!trusted) {
            current = new Snapshot(degraded(current.dispatch()), degraded(current.repair()));
        } else {
            current = new Snapshot(read(key("dispatch"), current.dispatch(), trace),
                    read(key("repair"), current.repair(), trace));
        }
        return current;
    }

    private Threshold read(String key, Threshold previous, String trace) {
        var headers = new HttpHeaders(); headers.setBearerAuth(token);
        headers.set("X-Caller-Service", "m3-ticket"); headers.set("X-Request-Id", trace);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var response = http.exchange(base + "/configs/" + key, HttpMethod.GET,
                        new HttpEntity<>(headers), JsonNode.class);
                JsonNode body = response.getBody();
                if (body == null || !body.isObject() || !key.equals(body.path("key").textValue())
                        || !positiveInt(body.path("value")) || !positiveLong(body.path("version"))
                        || !body.path("updatedAt").isTextual() || !body.has("updatedBy")
                        || (!body.path("updatedBy").isNull() && !positiveLong(body.path("updatedBy"))))
                    return degraded(previous);
                OffsetDateTime.parse(body.path("updatedAt").textValue());
                long version = body.path("version").longValue();
                Duration duration = Duration.ofMinutes(body.path("value").intValue());
                if (!("\"" + version + "\"").equals(response.getHeaders().getETag())
                        || (previous.version() != null && (version < previous.version()
                        || (version == previous.version() && !duration.equals(previous.duration())))))
                    return degraded(previous);
                return new Threshold(duration, version, "IDENTITY", false);
            } catch (RestClientResponseException unavailable) {
                if (!unavailable.getStatusCode().is5xxServerError()) return degraded(previous);
            } catch (RestClientException unavailable) {
                // Bounded retries only for transport/server failures.
            } catch (RuntimeException invalid) {
                return degraded(previous);
            }
        }
        return degraded(previous);
    }

    private static boolean positiveInt(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0;
    }
    private static boolean positiveLong(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0;
    }
    private static String key(String stage) { return String.join(".", "m3", stage, "timeout-minutes"); }
    private static Threshold degraded(Threshold value) {
        return new Threshold(value.duration(), value.version(), value.version() == null ? "DEPLOYMENT" : "LAST_GOOD", true);
    }
    @Override public synchronized void contribute(Info.Builder builder) {
        builder.withDetail("m3EscalationConfig",
                Map.of("dispatch", detail(current.dispatch()), "repair", detail(current.repair())));
    }
    private Map<String, Object> detail(Threshold value) {
        var detail = new LinkedHashMap<String, Object>();
        detail.put("seconds", value.duration().getSeconds()); detail.put("version", value.version());
        detail.put("source", value.source()); detail.put("degraded", value.degraded());
        return detail;
    }
    public record Threshold(Duration duration, Long version, String source, boolean degraded) {}
    public record Snapshot(Threshold dispatch, Threshold repair) {}
}
