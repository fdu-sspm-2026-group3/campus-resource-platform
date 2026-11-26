package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class TemplateIdempotencyTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;

    @Test void req_d_014_createReplaysExactFirstJsonAfterLaterEdit() {
        String code = code(), key = UUID.randomUUID().toString();
        var request = createBody(code);
        var first = write(HttpMethod.POST, code, key, request);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var later = write(HttpMethod.PUT, code, "later", updateBody("later", false));
        assertThat(later.getStatusCode()).isEqualTo(HttpStatus.OK);
        var beforeReplay = row(code);
        var replay = write(HttpMethod.POST, code, key, request);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(row(code)).isEqualTo(beforeReplay);
        assertThat(receipts(code)).isEqualTo(2);
    }

    @Test void req_d_014_updateReplayKeepsFirstJsonAndNeverOverwritesLaterEdit() {
        String code = createWithoutKey();
        var request = updateBody("first", null);
        var first = write(HttpMethod.PUT, code, "first-key", request);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(write(HttpMethod.PUT, code, "later-key", updateBody("later", false)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        var beforeReplay = row(code);
        var replay = write(HttpMethod.PUT, code, "first-key", request);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(row(code)).isEqualTo(beforeReplay);
        assertThat(beforeReplay).containsEntry("name", "later").containsEntry("enabled", false);
        assertThat(receipts(code)).isEqualTo(2);
    }

    @ParameterizedTest @ValueSource(strings = {"name", "subject", "body", "variables", "enabled"})
    void req_d_014_sameScopeKeyDifferentBodyConflicts(String field) {
        String code = createWithoutKey();
        var request = updateBody("first", null);
        assertThat(write(HttpMethod.PUT, code, "same", request).getStatusCode()).isEqualTo(HttpStatus.OK);
        var before = row(code);
        var changed = new LinkedHashMap<>(request);
        changed.put(field, switch (field) {
            case "variables" -> List.of("x", "extra");
            case "enabled" -> false;
            default -> "changed ${x}";
        });
        var response = write(HttpMethod.PUT, code, "same", changed);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).contains("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(row(code)).isEqualTo(before);
        assertThat(receipts(code)).isEqualTo(1);
    }

    @Test void req_d_014_jsonOrderAndExplicitNullEnabledReplayButExplicitBooleanConflicts() {
        String code = createWithoutKey();
        var request = updateBody("first", null);
        var first = write(HttpMethod.PUT, code, "same", request);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        var reordered = new LinkedHashMap<String, Object>();
        reordered.put("enabled", null);
        reordered.put("variables", request.get("variables"));
        reordered.put("body", request.get("body"));
        reordered.put("subject", request.get("subject"));
        reordered.put("name", request.get("name"));
        var replay = write(HttpMethod.PUT, code, "same", reordered);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        reordered.put("enabled", true);
        assertThat(write(HttpMethod.PUT, code, "same", reordered).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test void req_d_014_actorOperationAndCodeHaveIndependentKeyScopes() {
        String a = code(), b = code();
        assertThat(write(HttpMethod.POST, a, "shared", createBody(a)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(write(HttpMethod.POST, b, "shared", createBody(b)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var update = updateBody("admin90", null);
        assertThat(write(HttpMethod.PUT, a, "shared", update).getStatusCode()).isEqualTo(HttpStatus.OK);
        // A distinct signed principal receives its own current permission via real identity HTTP.
        IDENTITY.adminUsers.add(91L);
        var original = http.getRestTemplate().getInterceptors();
        http.getRestTemplate().setInterceptors(List.of((request, body, execution) -> {
            request.getHeaders().setBearerAuth(IDENTITY.token(91, null));
            return execution.execute(request, body);
        }));
        try {
            var second = write(HttpMethod.PUT, a, "shared", updateBody("admin91", null));
            assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(row(a)).containsEntry("name", "admin91");
        } finally {
            IDENTITY.adminUsers.remove(91L);
            http.getRestTemplate().setInterceptors(original);
        }
        assertThat(receipts(a)).isEqualTo(3);
        assertThat(receipts(b)).isEqualTo(1);
    }

    @Test void req_d_014_currentPermissionIsCheckedBeforeReplay() {
        String code = code();
        var request = createBody(code);
        assertThat(write(HttpMethod.POST, code, "key", request).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        IDENTITY.admin.set(false);
        try {
            var denied = write(HttpMethod.POST, code, "key", request);
            assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(denied.getBody()).contains("FORBIDDEN_MISSING_PERMISSION");
        } finally { IDENTITY.admin.set(true); }
        assertThat(receipts(code)).isEqualTo(1);
    }

    @ParameterizedTest @ValueSource(strings = {" ", "LONG"})
    void req_d_014_invalidKeyDoesNotPersistTemplateOrReceipt(String key) {
        String code = code();
        if ("LONG".equals(key)) key = "k".repeat(129);
        var response = write(HttpMethod.POST, code, key, createBody(code));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).contains("INVALID_ARGUMENT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_template WHERE code=?", Integer.class, code)).isZero();
        assertThat(receipts(code)).isZero();
    }

    @Test void req_d_014_noKeyBehaviorAndInvalidDefinitionRemainCompatible() {
        String code = createWithoutKey();
        var repeat = write(HttpMethod.POST, code, null, createBody(code));
        assertThat(repeat.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(repeat.getBody()).contains("\"code\":\"CONFLICT\"");
        assertThat(receipts(code)).isZero();
        String invalid = code();
        var bad = createBody(invalid);
        bad.put("body", "${undeclared}");
        assertThat(write(HttpMethod.POST, invalid, "key", bad).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(receipts(invalid)).isZero();
    }

    private String createWithoutKey() {
        String code = code();
        assertThat(write(HttpMethod.POST, code, null, createBody(code)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return code;
    }
    static String code() { return "IDEM_" + UUID.randomUUID().toString().replace("-", "").toUpperCase(); }
    static Map<String, Object> createBody(String code) {
        var body = updateBody("initial", null); body.put("code", code); return body;
    }
    static Map<String, Object> updateBody(String name, Boolean enabled) {
        var body = new LinkedHashMap<String, Object>();
        body.put("name", name); body.put("subject", "subject ${x}"); body.put("body", "body ${x}");
        body.put("variables", List.of("x"));
        if (enabled != null) body.put("enabled", enabled);
        return body;
    }
    ResponseEntity<String> write(HttpMethod method, String code, String key, Map<String, Object> body) {
        var headers = new HttpHeaders();
        if (key != null) headers.set("Idempotency-Key", key);
        return http.exchange("/api/d/notify/v1/templates" + (method == HttpMethod.PUT ? "/" + code : ""),
                method, new HttpEntity<>(body, headers), String.class);
    }
    Map<String, Object> row(String code) {
        return jdbc.queryForMap("SELECT name,subject,body,variables::text,enabled,created_at,updated_at FROM notify_template WHERE code=?", code);
    }
    int receipts(String code) {
        return jdbc.queryForObject("SELECT count(*) FROM notify_template_receipt WHERE template_code=?", Integer.class, code);
    }
}
