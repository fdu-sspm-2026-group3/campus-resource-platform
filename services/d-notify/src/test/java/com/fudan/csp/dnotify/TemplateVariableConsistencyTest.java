package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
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
import com.fudan.csp.dnotify.application.TemplateRenderer;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;

/** Real authenticated HTTP and PostgreSQL; fixtures represent previously stored admin errors. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class TemplateVariableConsistencyTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired TemplateRenderer renderer;

    @ParameterizedTest
    @ValueSource(strings = {"absent", "empty", "blank"})
    void req_d_014_rendererNeverSilentlyDropsRecognizedMissingVariable(String kind) {
        Map<String, String> values = switch (kind) {
            case "empty" -> Map.of("required", "");
            case "blank" -> Map.of("required", " ");
            default -> Map.of();
        };
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> renderer.render("${required}", values))
                .isInstanceOfSatisfying(NotifyException.class, error -> {
                    assertThat(error.code()).isEqualTo(ErrorCode.TEMPLATE_VARIABLE_MISSING);
                    assertThat(error.httpStatus()).isEqualTo(400);
                    assertThat(error.details().get("missing")).isEqualTo(List.of("required"));
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"subject", "body"})
    void req_d_014_createRejectsUndeclaredPlaceholders(String field) {
        String code = code();
        var definition = new java.util.HashMap<>(definition(List.of("declared")));
        definition.put("code", code);
        definition.put(field, "${missing} ${missing}");
        var response = write(HttpMethod.POST, "/templates", definition);
        assertInvalid(response, "missing");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_template WHERE code = ?",
                Integer.class, code)).isZero();
    }

    @Test
    void req_d_014_nullDeclarationRejectedWithoutSaving() {
        String code = code();
        var definition = new java.util.HashMap<>(definition(Arrays.asList("declared", null)));
        definition.put("code", code);
        var response = write(HttpMethod.POST, "/templates", definition);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_template WHERE code = ?",
                Integer.class, code)).isZero();
    }

    @Test
    void req_d_014_updateRejectsWithoutChangingOriginalTemplate() {
        String code = createValid(List.of("declared"));
        var before = rest.getForObject("/api/d/notify/v1/templates/" + code, Map.class);
        var replacement = new java.util.HashMap<>(definition(List.of("declared")));
        replacement.put("subject", "new ${missing}");
        replacement.put("body", "new body");
        replacement.put("enabled", false);
        assertInvalid(write(HttpMethod.PUT, "/templates/" + code, replacement), "missing");
        assertThat(rest.getForObject("/api/d/notify/v1/templates/" + code, Map.class))
                .isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"subject", "body"})
    void req_d_014_storedInvalidTemplateRejectsEvenWhenRequestProvidesUndeclaredValue(String field) {
        String code = createValid(List.of("declared"));
        // Existing data can predate validation. This is test DML, not schema or seed mutation.
        jdbc.update("UPDATE notify_template SET " + field + " = ? WHERE code = ?",
                "legacy ${missing}", code);
        String biz = UUID.randomUUID().toString();
        assertInvalid(send(biz, code, Map.of("declared", "ok", "missing", "supplied")), "missing");
        assertNoMessage(biz);
    }

    @Test
    void req_d_014_supersetDeclarationsRemainRequiredAndMissingValuesDoNotPersist() {
        String code = createValid(List.of("declared", "unused"));
        String biz = UUID.randomUUID().toString();
        var response = send(biz, code, Map.of("declared", "ok", "unused", " "));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code")).isEqualTo("TEMPLATE_VARIABLE_MISSING");
        assertThat(((Map<?, ?>) response.getBody().get("details")).get("missing"))
                .isEqualTo(List.of("unused"));
        assertNoMessage(biz);
        var accepted = send(biz, code, Map.of("declared", "ok", "unused", "required"));
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(accepted.getBody().get("subject")).isEqualTo("subject ok");
        assertThat(accepted.getBody().get("body")).isEqualTo("body ok");
    }

    @Test
    void req_d_014_existingSyntaxCaseDigitsUnderscoresDuplicatesAndLiteralReplacementWork() {
        String code = code();
        var definition = Map.of("code", code, "name", "syntax", "subject", "${A}/${a}/${1_a}/${_}",
                "body", "${A}${A} ${bad-key} ${中文} ${}",
                "variables", List.of("A", "a", "1_a", "_", "A", "extra"));
        assertThat(write(HttpMethod.POST, "/templates", definition).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        var response = send(UUID.randomUUID().toString(), code,
                Map.of("A", "$1\\path", "a", "lower", "1_a", "digit", "_", "underscore", "extra", "yes"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody().get("subject")).isEqualTo("$1\\path/lower/digit/underscore");
        assertThat(response.getBody().get("body"))
                .isEqualTo("$1\\path$1\\path ${bad-key} ${中文} ${}");
    }

    @Test
    void req_d_012_replayOfAcceptedMessageDoesNotRevalidateChangedTemplate() {
        String code = createValid(List.of("declared"));
        String biz = UUID.randomUUID().toString();
        var first = send(biz, code, Map.of("declared", "ok"));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        jdbc.update("UPDATE notify_template SET body = '${undeclared}' WHERE code = ?", code);
        var replay = send(biz, code, Map.of("declared", "ok"));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notify_delivery_attempt a
                JOIN notify_message m ON m.message_id = a.message_id WHERE m.biz_key = ?
                """, Integer.class, biz)).isEqualTo(1);
    }

    @Test
    void req_d_014_currentNotifyAdminIsStillRequired() {
        String code = code();
        var definition = new java.util.HashMap<>(definition(List.of("declared")));
        definition.put("code", code);
        IDENTITY.admin.set(false);
        try {
            var denied = write(HttpMethod.POST, "/templates", definition);
            assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(denied.getBody().get("code")).isEqualTo("FORBIDDEN_MISSING_PERMISSION");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_template WHERE code = ?",
                    Integer.class, code)).isZero();
        } finally {
            IDENTITY.admin.set(true);
        }
    }

    private String createValid(List<String> variables) {
        String code = code();
        var definition = new java.util.HashMap<>(definition(variables));
        definition.put("code", code);
        assertThat(write(HttpMethod.POST, "/templates", definition).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        return code;
    }

    private static Map<String, Object> definition(List<String> variables) {
        return Map.of("name", "consistency", "subject", "subject ${declared}",
                "body", "body ${declared}", "variables", variables);
    }

    private static String code() {
        return "CONSISTENCY_" + UUID.randomUUID().toString().replace("-", "").toUpperCase();
    }

    private ResponseEntity<Map> write(HttpMethod method, String path, Object body) {
        return rest.exchange("/api/d/notify/v1" + path, method, new HttpEntity<>(body), Map.class);
    }

    private ResponseEntity<Map> send(String biz, String code, Map<String, String> variables) {
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", biz);
        return rest.exchange("/api/d/notify/v1/messages", HttpMethod.POST, new HttpEntity<>(
                Map.of("bizKey", biz, "templateCode", code, "channel", "LOG",
                        "recipients", List.of(Map.of("userId", 1024)), "variables", variables),
                headers), Map.class);
    }

    private static void assertInvalid(ResponseEntity<Map> response, String undeclared) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
        assertThat(((Map<?, ?>) response.getBody().get("details")).get("undeclared"))
                .isEqualTo(List.of(undeclared));
    }

    private void assertNoMessage(String biz) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message WHERE biz_key = ?",
                Integer.class, biz)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notify_delivery_attempt a
                JOIN notify_message m ON m.message_id = a.message_id WHERE m.biz_key = ?
                """, Integer.class, biz)).isZero();
    }
}
