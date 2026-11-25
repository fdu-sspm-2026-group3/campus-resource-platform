package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real socket HTTP and actual changed-checksum repeatables, not a no-op restart. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "d-identity.audit.scheduler-enabled=false")
@Testcontainers
class IdentitySeedGuardHttpTest {
    private static final String BASE = "/api/d/identity/v1";
    private static final Path SQL = Path.of("src/main/resources/db/migration");
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway applicationFlyway;
    @TempDir Path temp;

    @BeforeEach
    void resetOwnedDatabase() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        var fixture = flyway(SQL);
        fixture.clean();
        fixture.migrate();
    }

    @ParameterizedTest
    @ValueSource(strings = {"role_permission", "user_role"})
    void req_p_023_seedReplayPreservesHttpRevocationAndExplicitRegrant(String table) throws Exception {
        String admin = login("demo.admin", "Admin#2026");
        String student = login("demo.student", "Demo#2026");
        long user = id("app_user", "username", "demo.student");
        long role = id("rbac_role", "code", "STUDENT");
        long permission = id("rbac_permission", "code", "SEAT_BOOK");
        boolean rolePermissions = table.equals("role_permission");
        String predicate = rolePermissions ? "role_id=" + role + " AND permission_id=" + permission
                : "user_id=" + user + " AND role_id=" + role;
        long original = jdbc.queryForObject("SELECT id FROM " + table + " WHERE " + predicate
                + " AND deleted_at IS NULL", Long.class);
        String path = rolePermissions ? "/admin/roles/" + role + "/permissions"
                : "/admin/users/" + user + "/roles";
        String field = rolePermissions ? "permissionIds" : "roleIds";
        List<Long> previous = rolePermissions ? jdbc.queryForList("SELECT permission_id FROM role_permission "
                + "WHERE role_id=? AND deleted_at IS NULL ORDER BY permission_id", Long.class, role) : List.of(role);
        List<Long> revoked = previous.stream().filter(i -> !i.equals(rolePermissions ? permission : role)).toList();
        assertDecision(student, user, true);
        assertThat(call(path, HttpMethod.PUT, Map.of(field, revoked), admin, "revoke").getStatusCode().value())
                .isEqualTo(200);
        assertDecision(student, user, false);
        long liveAfterRevoke = live(table);
        String history = jdbc.queryForObject("SELECT row_to_json(t)::text FROM " + table
                + " t WHERE id=?", String.class, original);
        Path replay = copyMigrations("replay");
        var migration = flyway(replay).migrate();
        assertThat(migration.migrationsExecuted).isGreaterThanOrEqualTo(8);
        assertThat(live(table)).as("seed must not restore the revoked relation").isEqualTo(liveAfterRevoke);
        assertThat(jdbc.queryForObject("SELECT row_to_json(t)::text FROM " + table + " t WHERE id=?",
                String.class, original)).isEqualTo(history);
        assertDecision(student, user, false);
        assertThat(flyway(replay).migrate().migrationsExecuted).isZero();
        assertThat(live(table)).isEqualTo(liveAfterRevoke);

        var first = call(path, HttpMethod.PUT, Map.of(field, previous), admin, "explicit-regrant");
        var repeated = call(path, HttpMethod.PUT, Map.of(field, previous), admin, "explicit-regrant");
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(repeated.getBody()).isEqualTo(first.getBody());
        assertThat(live(table)).isEqualTo(liveAfterRevoke + 1);
        assertThat(jdbc.queryForObject("SELECT id FROM " + table + " WHERE " + predicate
                + " AND deleted_at IS NULL", Long.class)).isGreaterThan(original);
        assertDecision(student, user, true);
        Path secondReplay = copyMigrations("second-replay");
        assertThat(flyway(secondReplay).migrate().migrationsExecuted).isGreaterThanOrEqualTo(8);
        assertThat(live(table)).isEqualTo(liveAfterRevoke + 1);
        assertDecision(student, user, true);
    }

    private Path copyMigrations(String name) throws Exception {
        Path directory = Files.createDirectory(temp.resolve(name));
        try (var paths = Files.list(SQL)) {
            for (Path p : paths.filter(p -> p.toString().endsWith(".sql")).toList()) {
                String contents = Files.readString(p);
                if (p.getFileName().toString().startsWith("R__")) contents += "\n-- replay " + name + "\n";
                Files.writeString(directory.resolve(p.getFileName()), contents);
            }
        }
        return directory;
    }

    private Flyway flyway(Path directory) {
        return Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("filesystem:" + directory.toAbsolutePath())
                .callbacks(applicationFlyway.getConfiguration().getCallbacks())
                .placeholders(Map.of("m2DemoRoomId", "0")).cleanDisabled(false).load();
    }

    private long id(String table, String field, String value) {
        return jdbc.queryForObject("SELECT id FROM " + table + " WHERE " + field + "=?", Long.class, value);
    }

    private long live(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE deleted_at IS NULL", Long.class);
    }

    private void assertDecision(String token, long user, boolean expected) {
        var me = call("/me", HttpMethod.GET, null, token, UUID.randomUUID().toString());
        assertThat(me.getStatusCode().value()).isEqualTo(200);
        boolean hasSeatBook = false;
        for (JsonNode permission : me.getBody().path("permissions")) {
            if (permission.asText().equals("SEAT_BOOK")) hasSeatBook = true;
        }
        assertThat(hasSeatBook).isEqualTo(expected);
        var decision = call("/authorize", HttpMethod.POST, Map.of("subjectId", user, "permission", "SEAT_BOOK"),
                token, UUID.randomUUID().toString());
        assertThat(decision.getStatusCode().value()).isEqualTo(200);
        assertThat(decision.getBody().path("allowed").asBoolean()).isEqualTo(expected);
    }

    private String login(String username, String password) {
        var response = call("/auth/login", HttpMethod.POST,
                Map.of("username", username, "password", password, "channel", "WEB"), null, UUID.randomUUID().toString());
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody().path("accessToken").asText();
    }

    private ResponseEntity<JsonNode> call(String path, HttpMethod method, Object body, String token, String key) {
        var headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", key);
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(BASE + path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
