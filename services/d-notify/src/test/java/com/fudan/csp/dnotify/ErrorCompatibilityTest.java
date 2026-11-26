package com.fudan.csp.dnotify;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Real JWT/current identity HTTP and PostgreSQL; response projection never authorizes. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class ErrorCompatibilityTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { ID.properties(r); }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    static final String API = "/api/d/notify/v1";
    @BeforeEach void reset() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        ID.admin.set(true); ID.serviceEnabled.set(true); ID.identityStatus.set(200); ID.malformedIdentity.set(false);
    }
    @AfterAll static void stopIdentity() { ID.server.stop(0); }

    @Test void req_d_013_legacyReadsUseFrozenErrorCodeForIdentityDependencyFailure() {
        ID.identityStatus.set(503);
        for (String path : List.of("/messages", "/messages/not-found", "/templates", "/templates/inbox", "/channels")) {
            error(call(HttpMethod.GET, path, ID.token(90, null), null, null), 503, "INTERNAL_ERROR");
        }
    }

    @Test void req_d_013_legacyWritesStayRejectedWithoutDatabaseSideEffects() {
        long messages = count("notify_message"), templates = count("notify_template");
        long receipts = count("notify_preference_receipt"), reads = count("notify_message_read");
        ID.identityStatus.set(503);
        var body = Map.of("bizKey", "compat-" + UUID.randomUUID(), "templateCode", "TICKET_ASSIGNED",
                "channel", "LOG", "recipients", List.of(Map.of("userId", 12)), "variables", Map.of());
        error(call(HttpMethod.POST, "/messages", ID.token(71, "m1-seat"), "m1-seat", body), 503, "INTERNAL_ERROR");
        error(call(HttpMethod.POST, "/templates", ID.token(90, null), null, Map.of()), 503, "INTERNAL_ERROR");
        error(call(HttpMethod.PUT, "/templates/TICKET_ASSIGNED", ID.token(90, null), null, Map.of()), 503, "INTERNAL_ERROR");
        error(call(HttpMethod.DELETE, "/messages/missing", ID.token(71, "m1-seat"), "m1-seat", null), 503, "INTERNAL_ERROR");
        assertThat(count("notify_message")).isEqualTo(messages);
        assertThat(count("notify_template")).isEqualTo(templates);
        assertThat(count("notify_preference_receipt")).isEqualTo(receipts);
        assertThat(count("notify_message_read")).isEqualTo(reads);
    }

    @Test void req_d_013_newEndpointsKeepCurrentIdentityErrorAndNeverWriteOnOutage() {
        long receipts = count("notify_preference_receipt"), reads = count("notify_message_read");
        ID.identityStatus.set(503);
        for (String path : List.of("/inbox", "/preferences", "/messages/missing/attempts")) {
            error(call(HttpMethod.GET, path, ID.token(12, null), null, null), 503, "IDENTITY_UNAVAILABLE");
        }
        error(call(HttpMethod.PUT, "/inbox/missing/read", ID.token(12, null), null, null), 503, "IDENTITY_UNAVAILABLE");
        error(call(HttpMethod.PUT, "/preferences", ID.token(12, null), null,
                Map.of("channels", List.of("LOG"))), 503, "IDENTITY_UNAVAILABLE");
        assertThat(count("notify_preference_receipt")).isEqualTo(receipts);
        assertThat(count("notify_message_read")).isEqualTo(reads);
    }

    @Test void req_d_013_identity401And403RemainAuthenticationRejectionOnBothSchemas() {
        for (int status : List.of(401, 403)) {
            ID.identityStatus.set(status);
            String code = status == 401 ? "UNAUTHENTICATED" : "FORBIDDEN_MISSING_PERMISSION";
            for (String path : List.of("/messages", "/inbox", "/preferences", "/messages/missing/attempts")) {
                error(call(HttpMethod.GET, path, ID.token(12, null), null, null), status, code);
            }
            error(call(HttpMethod.POST, "/messages", ID.token(71, "m1-seat"), "m1-seat", Map.of()), status, code);
        }
    }

    @Test void req_d_013_signedButMalformedCurrentIdentityNeverFallsBackToJwtPermissions() {
        ID.malformedIdentity.set(true);
        error(call(HttpMethod.GET, "/messages", ID.token(90, null), null, null), 503, "INTERNAL_ERROR");
        error(call(HttpMethod.GET, "/inbox", ID.token(90, null), null, null), 503, "IDENTITY_UNAVAILABLE");
        error(call(HttpMethod.POST, "/messages", ID.token(71, "m1-seat"), "m1-seat", Map.of()), 503, "INTERNAL_ERROR");
        error(call(HttpMethod.GET, "/preferences", ID.token(71, "m1-seat"), "m1-seat", null), 503, "IDENTITY_UNAVAILABLE");
    }

    @Test void req_d_013_localJwtAndSourceChecksKeepOriginalCodes() {
        for (String path : List.of("/messages", "/inbox", "/preferences")) {
            error(call(HttpMethod.GET, path, "invalid", null, null), 401, "UNAUTHENTICATED");
            error(call(HttpMethod.GET, path, ID.token(71, "m1-seat"), "m3-ticket", null),
                    403, "FORBIDDEN_MISSING_PERMISSION");
        }
        ID.admin.set(false);
        error(call(HttpMethod.PUT, "/templates/TICKET_ASSIGNED", ID.token(90, null), null, Map.of()),
                403, "FORBIDDEN_MISSING_PERMISSION");
        error(call(HttpMethod.GET, "/inbox", ID.token(71, "m1-seat"), "m1-seat", null),
                403, "FORBIDDEN_MISSING_PERMISSION");
    }

    private ResponseEntity<Map> call(HttpMethod method, String path, String token, String service, Object body) {
        var headers = new HttpHeaders(); headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Request-Id", UUID.randomUUID().toString());
        if (service != null) headers.set("X-Caller-Service", service);
        if (method == HttpMethod.POST || method == HttpMethod.PUT) headers.set("Idempotency-Key", UUID.randomUUID().toString());
        return http.exchange(API + path, method, new HttpEntity<>(body, headers), Map.class);
    }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class); }
    private void error(ResponseEntity<Map> response, int status, String code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody().get("code")).isEqualTo(code);
        assertThat(response.getBody().get("traceId")).isEqualTo(response.getHeaders().getFirst("X-Request-Id"));
        assertThat(response.getHeaders().getFirst("X-Service-Version")).startsWith("d-notify/");
        assertThat(response.getBody()).containsKeys("message", "details");
        assertThat(response.getBody().toString()).doesNotContain("SQLException", "stackTrace", "Bearer ", "permissions");
    }
}
