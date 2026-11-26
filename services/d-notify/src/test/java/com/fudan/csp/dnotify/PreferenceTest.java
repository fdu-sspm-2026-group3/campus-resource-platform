package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class PreferenceTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { ID.properties(r); }
    @Autowired TestRestTemplate http;
    @Test void req_d_013_preferencesArePersonalAndOldReceiptDoesNotRewriteLatest() {
        assertThat(call(12, HttpMethod.GET, null, null).getBody()).isEqualTo(Map.of("channels", List.of()));
        var first = call(12, HttpMethod.PUT, "pref-1", List.of("EMAIL", "LOG"));
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(call(13, HttpMethod.GET, null, null).getBody()).isEqualTo(Map.of("channels", List.of()));
        assertThat(call(12, HttpMethod.PUT, "pref-2", List.of("LOG")).getStatusCode().value()).isEqualTo(200);
        assertThat(call(12, HttpMethod.PUT, "pref-1", List.of("EMAIL", "LOG")).getBody()).isEqualTo(first.getBody());
        assertThat(call(12, HttpMethod.GET, null, null).getBody()).isEqualTo(Map.of("channels", List.of("LOG")));
        assertThat(call(12, HttpMethod.PUT, "pref-1", List.of("LOG")).getStatusCode().value()).isEqualTo(409);
    }
    @Test void req_d_013_invalidPreferencesAndServiceAreRejected() {
        for (var order : List.of(List.of("AUTO"), List.of("WECHAT"), List.of("LOG", "LOG"))) {
            assertThat(call(22, HttpMethod.PUT, "invalid-" + order, order).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(call(22, HttpMethod.PUT, null, List.of()).getStatusCode().value()).isEqualTo(400);
        ID.identityStatus.set(403);
        try { assertThat(call(22, HttpMethod.PUT, "revoked", List.of()).getStatusCode().value()).isEqualTo(403); }
        finally { ID.identityStatus.set(200); }
        var h = new HttpHeaders(); h.setBearerAuth(ID.token(71, "m1-seat")); h.set("X-Caller-Service", "m1-seat");
        assertThat(http.exchange("/api/d/notify/v1/preferences", HttpMethod.GET,
                new HttpEntity<>(h), Map.class).getStatusCode().value()).isEqualTo(403);
    }
    private ResponseEntity<Map> call(long user, HttpMethod method, String key, List<String> channels) {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        var h = new HttpHeaders(); h.setBearerAuth(ID.token(user, null));
        if (key != null) h.set("Idempotency-Key", key);
        return http.exchange("/api/d/notify/v1/preferences", method,
                new HttpEntity<>(channels == null ? null : Map.of("channels", channels), h), Map.class);
    }
}
