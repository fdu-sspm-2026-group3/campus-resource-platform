package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.AuditDelivery;
import com.nimbusds.jwt.JWTParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Full operator Make/Python -> real HTTP -> PG/JWT integration, without a transport stub. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "d-identity.jwt.ttl-seconds=6", "d-identity.jwt.clock-skew-seconds=0",
        "d-identity.audit.scheduler-enabled=false"
})
@Testcontainers
class IdentityCredentialToolHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @TempDir Path directory;
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuditDelivery delivery;
    @Autowired Clock clock;

    @Test
    void req_d_002_realOperatorToolsIssueRenewExpireRecoverAndRevoke() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Path admin = directory.resolve("admin.json");
        Files.writeString(admin, json.writeValueAsString(Map.of(
                "username", "demo.admin", "password", "Admin#2026", "environment", "dev")));
        Files.setPosixFilePermissions(admin, PosixFilePermissions.fromString("rw-------"));
        run("identity-service-issue");
        run("identity-service-issue");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_identity WHERE deleted_at IS NULL",
                Long.class)).isEqualTo(1);
        run("identity-service-renew");
        String original = token();
        assertM1Slots(original);
        assertThat(config(original).getStatusCode().value()).isEqualTo(200);
        long originalExpiry = JWTParser.parse(original).getJWTClaimsSet().getExpirationTime().toInstant().getEpochSecond();
        run("identity-service-watch");
        String renewed = token();
        assertM1Slots(renewed);
        assertThat(config(renewed).getBody().path("value").asInt()).isEqualTo(15);
        assertThat(original.equals(renewed)).isFalse();
        await().atMost(Duration.ofSeconds(10)).until(() -> clock.instant().getEpochSecond() > originalExpiry);
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        assertThat(submit(original).getStatusCode().value()).isEqualTo(401);
        assertThat(submit(renewed).getStatusCode().value()).isEqualTo(202);
        delivery.drain();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event", Long.class)).isEqualTo(1);
        run("identity-service-renew");
        String beforeRevocation = token();
        run("identity-service-revoke");
        run("identity-service-revoke");
        assertThat(submit(beforeRevocation).getStatusCode().value()).isEqualTo(403);
        assertThat(config(beforeRevocation).getStatusCode().value()).isEqualTo(403);
        JsonNode credentials = json.readTree(Files.readString(directory.resolve("service.json")));
        assertThat(credentials.path("stage").asText()).isEqualTo("revoked");
        assertThat(credentials.has("password")).isFalse();
        assertThat(json.readTree(Files.readString(directory.resolve("token.json"))).has("accessToken")).isFalse();
        assertThat(Files.readString(directory.resolve("token.env")))
                .isEqualTo("D_IDENTITY_AUDIT_TOKEN=\nD_NOTIFY_M1_TOKEN=\nM1_CHECKIN_CONFIG_TOKEN=\n");
        assertThat(Files.getPosixFilePermissions(directory.resolve("service.json")))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    private void assertM1Slots(String issued) throws Exception {
        var values = new java.util.Properties();
        values.load(new java.io.StringReader(Files.readString(directory.resolve("token.env"))));
        assertThat(values.containsKey("M1_CHECKIN_CONFIG_TOKEN")).as("M1 config slot exists").isTrue();
        assertThat(issued.equals(values.getProperty("M1_CHECKIN_CONFIG_TOKEN"))).isTrue();
        assertThat(issued.equals(values.getProperty("D_IDENTITY_AUDIT_TOKEN"))).isTrue();
        assertThat(issued.equals(values.getProperty("D_NOTIFY_M1_TOKEN"))).isTrue();
        var permissions = json.readTree(Files.readString(directory.resolve("service.json"))).path("permissions");
        assertThat(permissions).extracting(JsonNode::asText).containsExactly("AUDIT_SUBMIT");
    }

    private ResponseEntity<JsonNode> config(String token) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("X-Caller-Service", "m1-seat");
        return http.exchange("/api/d/identity/v1/configs/m1.checkin.window-minutes", HttpMethod.GET,
                new HttpEntity<>(null, headers), JsonNode.class);
    }

    private String token() throws Exception {
        return json.readTree(Files.readString(directory.resolve("token.json"))).path("accessToken").asText();
    }

    private void run(String target) throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("scripts/identity_credentials.py"))) root = root.getParent();
        if (root == null) throw new IllegalStateException("Repository scripts unavailable");
        Process process = new ProcessBuilder("make", target, "ENV=dev",
                "IDENTITY_BASE_URL=http://127.0.0.1:" + port + "/api/d/identity/v1",
                "IDENTITY_ADMIN_FILE=" + directory.resolve("admin.json"),
                "IDENTITY_CREDENTIALS_FILE=" + directory.resolve("service.json"),
                "IDENTITY_TOKEN_FILE=" + directory.resolve("token.json"),
                "IDENTITY_TOKEN_ENV_FILE=" + directory.resolve("token.env"),
                "IDENTITY_SERVICE=m1-seat", "IDENTITY_USERNAME=tool.http.fixture",
                "IDENTITY_GRANTS=AUDIT_SUBMIT", "IDENTITY_APPLY=0", "IDENTITY_WATCH_CYCLES=2")
                .directory(root.toFile()).redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw new IllegalStateException("Operator tool timed out");
        }
        // Drain output but do not quote it in failure diagnostics: it may regress to contain a secret.
        process.getInputStream().readAllBytes();
        assertThat(process.exitValue()).as("real operator command exit").isZero();
    }

    private ResponseEntity<JsonNode> submit(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        headers.set("X-Caller-Service", "m1-seat");
        headers.set("Content-Type", "application/json");
        JsonNode event = json.createObjectNode().put("eventId", UUID.randomUUID().toString())
                .put("service", "m1-seat").putNull("actorId").put("actorType", "SYSTEM")
                .put("action", "TOOL_TEST").put("resourceType", "room").put("resourceId", "2")
                .put("occurredAt", clock.instant().toString()).put("requestId", UUID.randomUUID().toString());
        return http.exchange("/api/d/identity/v1/audit-events", HttpMethod.POST,
                new HttpEntity<>(event, headers), JsonNode.class);
    }
}
