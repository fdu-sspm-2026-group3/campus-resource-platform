package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class NotifySecurityTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) { ID.properties(registry); }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    static final String API = "/api/d/notify/v1";

    @BeforeEach void prepare() {
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(
                java.net.http.HttpClient.newHttpClient());
        http.getRestTemplate().setRequestFactory(factory);
        jdbc.update("DELETE FROM notify_message");
        jdbc.update("INSERT INTO notify_template(code,name,subject,body,variables) "
                + "VALUES ('SECURITY_TEST','安全','通知','正文','[]') ON CONFLICT (code) DO NOTHING");
        ID.admin.set(true); ID.serviceEnabled.set(true); ID.identityStatus.set(200);
    }
    @Test void req_d_002_anonymousAndInvalidTokensNeverReadOrWrite() {
        error(call(HttpMethod.GET, "/messages", null, null, null), 401, "UNAUTHENTICATED");
        for (String token : List.of("invalid", ID.token("12", null, "wrong", 4102444800L),
                ID.token("0", null, "csp-d-identity", 4102444800L),
                ID.token("12", null, "csp-d-identity", null),
                ID.token("12", null, "csp-d-identity", 1L))) {
            error(call(HttpMethod.POST, "/messages", token, null, body("bad")), 401, "UNAUTHENTICATED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message", Integer.class)).isZero();
    }
    @Test void req_d_012_userCannotImpersonateServiceAndRevokedServiceCannotSend() {
        error(call(HttpMethod.POST, "/messages", ID.token(12, null), "m1-seat", body("forged")),
                403, "FORBIDDEN_MISSING_PERMISSION");
        error(call(HttpMethod.POST, "/messages", ID.token(71, "m1-seat"), "m3-ticket", body("mismatch")),
                403, "FORBIDDEN_MISSING_PERMISSION");
        ID.serviceEnabled.set(false);
        error(call(HttpMethod.POST, "/messages", ID.token(71, "m1-seat"), "m1-seat", body("revoked")),
                403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message", Integer.class)).isZero();
    }
    @Test void req_d_016_userListAndDetailsAreOwnedAndRecipientsAreMinimized() {
        String id = create("owned", "m1-seat");
        var unrelated = new java.util.HashMap<String, Object>(body("another-user"));
        unrelated.put("recipients", List.of(Map.of("userId", 14)));
        assertThat(call(HttpMethod.POST, "/messages", ID.token(71, "m1-seat"), "m1-seat", unrelated)
                .getStatusCode().value()).isEqualTo(202);
        var list = call(HttpMethod.GET, "/messages", ID.token(12, null), null, null);
        assertThat(list.getStatusCode().value()).isEqualTo(200);
        assertThat(list.getBody().get("total")).isEqualTo(1);
        Map item = (Map) ((List) list.getBody().get("items")).get(0);
        assertThat((List) item.get("recipients")).containsExactly(Map.of("userId", 12));
        var detail = call(HttpMethod.GET, "/messages/" + id, ID.token(12, null), null, null);
        assertThat((List) detail.getBody().get("recipients")).containsExactly(Map.of("userId", 12));
        error(call(HttpMethod.GET, "/messages?recipientUserId=13", ID.token(12, null), null, null),
                403, "FORBIDDEN_MISSING_PERMISSION");
        error(call(HttpMethod.GET, "/messages/" + id, ID.token(14, null), null, null),
                403, "FORBIDDEN_MISSING_PERMISSION");
        error(call(HttpMethod.DELETE, "/messages/" + id, ID.token(12, null), null, null),
                403, "FORBIDDEN_MISSING_PERMISSION");
    }
    @Test void req_d_015_serviceCannotReadReplayOrCancelAnotherServiceMessage() {
        String id = create("source", "m1-seat");
        String other = ID.token(73, "m3-ticket");
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.DELETE)) {
            error(call(method, "/messages/" + id, other, "m3-ticket", null),
                    403, "FORBIDDEN_MISSING_PERMISSION");
        }
        error(call(HttpMethod.POST, "/messages", other, "m3-ticket", body("source")),
                403, "FORBIDDEN_MISSING_PERMISSION");
        var list = call(HttpMethod.GET, "/messages", other, "m3-ticket", null);
        assertThat(list.getBody().get("total")).isEqualTo(0);
        assertThat(call(HttpMethod.DELETE, "/messages/" + id, ID.token(71, "m1-seat"),
                "m1-seat", null).getStatusCode().value()).isEqualTo(200);
    }
    @Test void req_d_014_currentAdminPermissionOverridesStaleJwtClaims() {
        ID.admin.set(false);
        error(call(HttpMethod.PUT, "/templates/SECURITY_TEST", ID.token(90, null), null,
                Map.of("name","安全","subject","修改","body","正文","variables",List.of())),
                403, "FORBIDDEN_MISSING_PERMISSION");
        ID.admin.set(true);
        assertThat(call(HttpMethod.PUT, "/templates/SECURITY_TEST", ID.token(90, null), null,
                Map.of("name","安全","subject","修改","body","正文","variables",List.of()))
                .getStatusCode().value()).isEqualTo(200);
    }
    @Test void req_d_002_identityFailureDoesNotAuthorizeFromTokenSnapshot() {
        ID.identityStatus.set(503);
        error(call(HttpMethod.POST, "/messages", ID.token(71, "m1-seat"), "m1-seat", body("outage")),
                503, "IDENTITY_UNAVAILABLE");
        error(call(HttpMethod.GET, "/messages", ID.token(90, null), null, null),
                503, "IDENTITY_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message", Integer.class)).isZero();
    }
    @Test void req_d_002_disabledAccountAndCachedPublicKeyAreHandled() {
        assertThat(call(HttpMethod.GET, "/channels", ID.token(12, null), null, null)
                .getStatusCode().value()).isEqualTo(200);
        int jwksRequests = ID.jwksRequests.get();
        ID.identityStatus.set(401);
        error(call(HttpMethod.GET, "/messages", ID.token(12, null), null, null), 401, "UNAUTHENTICATED");
        assertThat(ID.jwksRequests.get()).isEqualTo(jwksRequests);
    }
    @Test void req_d_016_legacyUnknownSourceIsAdminOnlyForServiceOperations() {
        String id = create("legacy", "m1-seat");
        jdbc.update("UPDATE notify_message SET source_service=NULL WHERE message_id=?", id);
        error(call(HttpMethod.DELETE, "/messages/" + id, ID.token(71, "m1-seat"), "m1-seat", null),
                403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(call(HttpMethod.DELETE, "/messages/" + id, ID.token(90, null), null, null)
                .getStatusCode().value()).isEqualTo(200);
    }
    String create(String key, String service) {
        var response = call(HttpMethod.POST, "/messages", ID.token(71, service), service, body(key));
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        return (String) response.getBody().get("messageId");
    }
    Map<String, Object> body(String key) {
        return Map.of("bizKey",key,"templateCode","SECURITY_TEST","channel","LOG",
                "recipients",List.of(Map.of("userId",12,"email","test@example.invalid"),Map.of("userId",13)),
                "variables",Map.of(),"scheduledAt","2099-01-01T00:00:00Z");
    }
    ResponseEntity<Map> call(HttpMethod method, String path, String token, String caller, Object body) {
        var headers = new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        if (caller != null) headers.set("X-Caller-Service", caller);
        if (body instanceof Map map && map.containsKey("bizKey")) headers.set("Idempotency-Key", map.get("bizKey").toString());
        return http.exchange(API + path, method, new HttpEntity<>(body, headers), Map.class);
    }
    void error(ResponseEntity<Map> response, int status, String code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody().get("code")).isEqualTo(code);
        assertThat(response.getBody().get("traceId")).isEqualTo(response.getHeaders().getFirst("X-Request-Id"));
        assertThat(response.getHeaders().getFirst("X-Service-Version")).startsWith("d-notify/");
    }
}
