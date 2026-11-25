package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

/** Actual HTTP socket and committed PG transactions, including failed durable writes. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "d-identity.audit.scheduler-enabled=false")
@Testcontainers
class RoomDurationInitializeHttpTest {
    private static final String BASE = "/api/d/identity/v1";
    private static final String KEY = "m2.room.1.max-booking-minutes";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void req_d_005_resetOnlyDisposableDatabaseAndExposeHttpErrors() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        var fixture = Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId", "0"))
                .cleanDisabled(false).load();
        fixture.clean();
        fixture.migrate();
    }

    @ParameterizedTest
    @ValueSource(ints = {60, 120, 2147483647})
    void req_d_005_initializationPersistsVersionOneHistoryAndCurrentOperator(int value) throws Exception {
        String token = admin();
        error(call(HttpMethod.GET, "/configs/" + KEY, token, null, null), 404, "CONFIG_KEY_NOT_FOUND");
        var response = initialize(KEY, token, "initial", "{\"value\":" + value + "}");
        JsonNode entry = ok(response, 201);
        long operator = user("demo.admin");
        assertThat(entry.path("key").asText()).isEqualTo(KEY);
        assertThat(entry.path("value").asInt()).isEqualTo(value);
        assertThat(entry.path("version").asLong()).isEqualTo(1);
        assertThat(entry.path("updatedBy").asLong()).isEqualTo(operator);
        assertThat(response.getHeaders().getETag()).isEqualTo("\"1\"");
        assertThat(ok(call(HttpMethod.GET, "/configs/" + KEY, token, null, null), 200)).isEqualTo(entry);
        assertThat(jdbc.queryForMap("SELECT old_value IS NULL AS old_absent,new_value::text AS value,"
                + "h.version,changed_by,changed_at=updated_at AS same_time FROM system_config_history h "
                + "JOIN system_config c USING(config_key) WHERE config_key=?", KEY))
                .containsEntry("old_absent", true).containsEntry("value", Integer.toString(value))
                .containsEntry("version", 1L).containsEntry("changed_by", operator).containsEntry("same_time", true);
        assertThat(count("SELECT count(*) FROM login_receipt WHERE response->>'key'=?", KEY)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT protection_version FROM login_receipt WHERE response->>'key'=?",
                Integer.class, KEY)).isEqualTo(1);
    }

    @Test
    void req_d_005_original201ReplaysAfterPutAndOtherIntentNeverOverwrites() throws Exception {
        String token = admin();
        var first = initialize(KEY, token, "stable", "{\"value\":60}");
        ok(first, 201);
        ok(call(HttpMethod.PUT, "/configs/" + KEY, token, "stable", "{\"value\":120}"), 200);
        var replay = initialize(KEY, token, "stable", "{\"value\":60}");
        ok(replay, 201);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getETag()).isEqualTo(first.getHeaders().getETag());
        error(initialize(KEY, token, "stable", "{\"value\":180}"), 409,
                "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        for (int value : new int[]{60, 120, 180})
            error(initialize(KEY, token, "other-" + value, "{\"value\":" + value + "}"), 409, "CONFLICT");
        assertThat(ok(call(HttpMethod.GET, "/configs/" + KEY, token, null, null), 200).path("value").asInt())
                .isEqualTo(120);
        assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", KEY)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM login_receipt WHERE response->>'key'=?", KEY)).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"59", "-1", "60.0", "60.5", "2147483648", "9223372036854775808",
            "\"60\"", "true", "null", "[]", "{}"})
    void req_d_005_invalidValueDoesNotConsumeIntentOrCreateAnything(String value) throws Exception {
        String token = admin();
        error(initialize(KEY, token, "correctable", "{\"value\":" + value + "}"), 400, "INVALID_ARGUMENT");
        absent(KEY);
        ok(initialize(KEY, token, "correctable", "{\"value\":60}"), 201);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "null", "{}", "{\"value\":60,\"updatedBy\":1}",
            "{\"value\":60,\"version\":1}"})
    void req_d_005_bodyMustContainOnlyValue(String body) throws Exception {
        error(initialize(KEY, admin(), "body", body), 400, "INVALID_ARGUMENT");
        absent(KEY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"m1.booking.max-hours", "other.new", "m2.room.0.max-booking-minutes",
            "m2.room.01.max-booking-minutes", "m2.room.-1.max-booking-minutes",
            "m2.room.1.other", "m2.room.9223372036854775808.max-booking-minutes"})
    void req_d_005_onlyCanonicalRoomDurationNamespaceCanBeInitialized(String key) throws Exception {
        String token = admin();
        long before = count("SELECT count(*) FROM system_config");
        error(initialize(key, token, "namespace", "{\"value\":60}"), 400, "INVALID_ARGUMENT");
        assertThat(count("SELECT count(*) FROM system_config")).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM system_config_history")).isZero();
    }

    @Test
    void req_d_005_positiveInt64BoundaryAndDifferentPathsHaveSeparateIntents() throws Exception {
        String token = admin();
        ok(initialize(KEY, token, "path", "{\"value\":60}"), 201);
        String other = "m2.room.9223372036854775807.max-booking-minutes";
        ok(initialize(other, token, "path", "{\"value\":120}"), 201);
        assertThat(count("SELECT count(*) FROM system_config_history")).isEqualTo(2);
    }

    @Test
    void req_d_005_invalidRequestKeyAndOrdinaryPutStillCannotCreate() throws Exception {
        String token = admin();
        for (String key : new String[]{null, "", " ".repeat(3), "a".repeat(129)})
            error(initialize(KEY, token, key, "{\"value\":60}"), 400, "INVALID_ARGUMENT");
        error(call(HttpMethod.PUT, "/configs/" + KEY, token, "put-missing", "{\"value\":60}"),
                404, "CONFIG_KEY_NOT_FOUND");
        absent(KEY);
        ok(initialize(KEY, token, "put-missing", "{\"value\":60}"), 201);
    }

    @Test
    void req_d_005_permissionRevocationPrecedesReplayAndAccountStateStillApplies() throws Exception {
        String token = admin();
        var first = initialize(KEY, token, "access", "{\"value\":60}");
        ok(first, 201);
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id="
                + "(SELECT id FROM rbac_permission WHERE code='SYSTEM_CONFIG_WRITE')");
        error(initialize(KEY, token, "access", "{\"value\":60}"), 403, "FORBIDDEN_MISSING_PERMISSION");
        error(initialize(KEY, token, "access", "{\"value\":120}"), 403, "FORBIDDEN_MISSING_PERMISSION");
        jdbc.update("UPDATE role_permission SET deleted_at=NULL WHERE permission_id="
                + "(SELECT id FROM rbac_permission WHERE code='SYSTEM_CONFIG_WRITE')");
        assertThat(ok(initialize(KEY, token, "access", "{\"value\":60}"), 201)).isEqualTo(json.readTree(first.getBody()));
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username='demo.admin'");
        error(initialize(KEY, token, "access", "{\"value\":60}"), 403, "ACCOUNT_DISABLED");
        jdbc.update("UPDATE app_user SET enabled=TRUE,deleted_at=CURRENT_TIMESTAMP WHERE username='demo.admin'");
        error(initialize(KEY, token, "access", "{\"value\":60}"), 401, "UNAUTHENTICATED");
        assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", KEY)).isEqualTo(1);
    }

    @Test
    void req_d_005_currentGrantWithoutReloginAndCallerIsolation() throws Exception {
        String token = login("demo.student", "Demo#2026");
        error(initialize(KEY, null, "anonymous", "{\"value\":60}"), 401, "UNAUTHENTICATED");
        error(initialize(KEY, token, "user", "{\"value\":60}"), 403, "FORBIDDEN_MISSING_PERMISSION");
        absent(KEY);
        jdbc.update("INSERT INTO role_permission(role_id,permission_id) SELECT r.id,p.id FROM rbac_role r "
                + "CROSS JOIN rbac_permission p WHERE r.code='STUDENT' AND p.code='SYSTEM_CONFIG_WRITE'");
        ok(initialize(KEY, token, "user", "{\"value\":60}"), 201);
        error(initialize(KEY, admin(), "user", "{\"value\":60}"), 409, "CONFLICT");
        assertThat(jdbc.queryForObject("SELECT changed_by FROM system_config_history WHERE config_key=?",
                Long.class, KEY)).isEqualTo(user("demo.student"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"system_config_history", "login_receipt"})
    void req_d_005_historyOrReceiptFailureRollsBackEntireInitialization(String table) throws Exception {
        String token = admin();
        jdbc.execute("CREATE FUNCTION reject_initialization() RETURNS trigger LANGUAGE plpgsql AS "
                + "'BEGIN RAISE EXCEPTION ''fixture write failure''; END'");
        jdbc.execute("CREATE TRIGGER reject_initialization BEFORE INSERT ON " + table
                + " FOR EACH ROW EXECUTE FUNCTION reject_initialization()");
        try {
            error(initialize(KEY, token, "atomic", "{\"value\":60}"), 500, "INTERNAL_ERROR");
            absent(KEY);
        } finally {
            jdbc.execute("DROP TRIGGER reject_initialization ON " + table);
            jdbc.execute("DROP FUNCTION reject_initialization()");
        }
        ok(initialize(KEY, token, "atomic", "{\"value\":60}"), 201);
        assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", KEY)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SAME", "DIFFERENT", "DIFFERENT_BODY"})
    void req_d_005_concurrentRequestsCreateExactlyOneCommittedConfiguration(String mode) throws Exception {
        String token = admin();
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            var jobs = new java.util.ArrayList<Future<ResponseEntity<String>>>();
            for (int i = 0; i < 2; i++) {
                String intent = mode.equals("DIFFERENT") ? "race-" + i : "race";
                int value = mode.equals("SAME") ? 60 : 60 + i * 60;
                jobs.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return initialize(KEY, token, intent, "{\"value\":" + value + "}");
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var one = jobs.get(0).get(30, TimeUnit.SECONDS);
            var two = jobs.get(1).get(30, TimeUnit.SECONDS);
            if (mode.equals("SAME")) {
                ok(one, 201); ok(two, 201);
                assertThat(one.getBody()).isEqualTo(two.getBody());
            } else {
                assertThat(List.of(one.getStatusCode().value(), two.getStatusCode().value()))
                        .containsExactlyInAnyOrder(201, 409);
                error(one.getStatusCode().value() == 409 ? one : two, 409,
                        mode.equals("DIFFERENT") ? "CONFLICT" : "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
            }
            assertThat(count("SELECT count(*) FROM system_config WHERE config_key=? AND version=1", KEY)).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", KEY)).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM login_receipt WHERE response->>'key'=?", KEY)).isEqualTo(1);
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private ResponseEntity<String> initialize(String key, String token, String intent, String body) {
        return call(HttpMethod.POST, "/configs/" + key + ":initialize", token, intent, body);
    }
    private ResponseEntity<String> call(HttpMethod method, String path, String token, String intent, String body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        if (intent != null) headers.set("Idempotency-Key", intent);
        return http.exchange(BASE + path, method, new HttpEntity<>(body, headers), String.class);
    }
    private JsonNode ok(ResponseEntity<String> response, int status) throws Exception {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        return json.readTree(response.getBody());
    }
    private void error(ResponseEntity<String> response, int status, String code) throws Exception {
        JsonNode body = ok(response, status);
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("traceId").asText()).isNotBlank();
        assertThat(body.path("message").asText()).isNotBlank();
    }
    private void absent(String key) {
        assertThat(count("SELECT count(*) FROM system_config WHERE config_key=?", key)).isZero();
        assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", key)).isZero();
        assertThat(count("SELECT count(*) FROM login_receipt WHERE response->>'key'=?", key)).isZero();
    }
    private long count(String sql, Object... args) { return jdbc.queryForObject(sql, Long.class, args); }
    private long user(String name) {
        return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
    }
    private String admin() throws Exception { return login("demo.admin", "Admin#2026"); }
    private String login(String name, String password) throws Exception {
        var response = call(HttpMethod.POST, "/auth/login", null, UUID.randomUUID().toString(),
                json.writeValueAsString(Map.of("username", name, "password", password, "channel", "WEB")));
        return ok(response, 200).path("accessToken").asText();
    }
}
