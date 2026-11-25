package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.infrastructure.SigningKeyFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** An explicit key replacement is disruptive; the same service password restores only its own binding. */
@Testcontainers
class IdentityExplicitKeyReplacementTest {
    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final TestRestTemplate http = new TestRestTemplate();

    @Test
    void req_d_002_explicitKeyReplacementRejectsOldSignaturesAndServiceLoginRecovers() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Path originalKey = directory.resolve("original/signing.jwk");
        Path replacementKey = directory.resolve("replacement/signing.jwk");
        String oldKid = SigningKeyFile.load(originalKey, true).getKeyID();
        String newKid = SigningKeyFile.load(replacementKey, true).getKeyID();
        byte[] originalBytes = Files.readAllBytes(originalKey);
        assertThat(newKid).isNotEqualTo(oldKid);
        Path admin = directory.resolve("admin.json");
        Files.writeString(admin, json.writeValueAsString(Map.of(
                "username", "demo.admin", "password", "Admin#2026", "environment", "dev")));
        Files.setPosixFilePermissions(admin, PosixFilePermissions.fromString("rw-------"));
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        String originalUser, originalService;
        try (var first = start(originalKey)) {
            String base = base(first);
            assertThat(call(base, "/.well-known/jwks.json", HttpMethod.GET, null, null)
                    .getBody().path("keys").get(0).path("kid").asText()).isEqualTo(oldKid);
            originalUser = login(base, "rotation-retained-receipt");
            runTool("identity-service-issue", base);
            runTool("identity-service-renew", base);
            originalService = savedToken();
        }
        try (var replacement = start(replacementKey)) {
            String base = base(replacement);
            assertThat(call(base, "/.well-known/jwks.json", HttpMethod.GET, null, null)
                    .getBody().path("keys").get(0).path("kid").asText()).isEqualTo(newKid);
            assertThat(call(base, "/me", HttpMethod.GET, null, originalUser).getStatusCode().value()).isEqualTo(401);
            assertThat(call(base, "/me", HttpMethod.GET, null, originalService).getStatusCode().value()).isEqualTo(401);
            assertThat(login(base, "rotation-retained-receipt").equals(originalUser))
                    .as("RSA replacement must preserve independent receipt matching").isTrue();
            assertThat(call(base, "/me", HttpMethod.GET, null, login(base)).getStatusCode().value()).isEqualTo(200);
            runTool("identity-service-renew", base);
            assertThat(savedToken().equals(originalService)).isFalse();
            assertThat(call(base, "/me", HttpMethod.GET, null, savedToken()).getStatusCode().value()).isEqualTo(200);
            runTool("identity-service-revoke", base);
        }
        assertThat(Arrays.equals(originalBytes, Files.readAllBytes(originalKey))).isTrue();
    }

    private ConfigurableApplicationContext start(Path key) {
        var properties = new java.util.HashMap<String,Object>(Map.of(
                "server.port", "0", "spring.datasource.url", PG.getJdbcUrl(),
                "spring.datasource.username", PG.getUsername(), "spring.datasource.password", PG.getPassword(),
                "d-identity.jwt.key-file", key.toString(), "d-identity.jwt.key-create-enabled", "false",
                "d-identity.jwt.ephemeral-enabled", "false", "d-identity.audit.scheduler-enabled", "false"));
        properties.put("d-identity.receipts.key-file", directory.resolve("receipts/mac.key").toString());
        properties.put("d-identity.receipts.key-create-enabled", true);
        properties.put("d-identity.receipts.ephemeral-enabled", false);
        return new SpringApplicationBuilder(DIdentityApplication.class).profiles("test")
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("explicit-rotation-fixture", properties))).run();
    }

    private String base(ConfigurableApplicationContext context) {
        int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        return "http://127.0.0.1:" + port + "/api/d/identity/v1";
    }

    private String login(String base) { return login(base, UUID.randomUUID().toString()); }

    private String login(String base, String requestKey) {
        var response = callWithKey(base, "/auth/login", HttpMethod.POST,
                Map.of("username", "demo.student", "password", "Demo#2026", "channel", "WEB"), null, requestKey);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody().path("accessToken").asText();
    }

    private ResponseEntity<JsonNode> call(String base, String path, HttpMethod method, Object body, String token) {
        return callWithKey(base, path, method, body, token, UUID.randomUUID().toString());
    }

    private ResponseEntity<JsonNode> callWithKey(String base, String path, HttpMethod method, Object body,
            String token, String requestKey) {
        var headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", requestKey);
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(base + path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private String savedToken() throws Exception {
        return json.readTree(Files.readString(directory.resolve("token.json"))).path("accessToken").asText();
    }

    private void runTool(String target, String base) throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("scripts/identity_credentials.py"))) root = root.getParent();
        if (root == null) throw new IllegalStateException("Repository scripts unavailable");
        Process process = new ProcessBuilder("make", target, "ENV=dev", "IDENTITY_BASE_URL=" + base,
                "IDENTITY_ADMIN_FILE=" + directory.resolve("admin.json"),
                "IDENTITY_CREDENTIALS_FILE=" + directory.resolve("service.json"),
                "IDENTITY_TOKEN_FILE=" + directory.resolve("token.json"),
                "IDENTITY_TOKEN_ENV_FILE=" + directory.resolve("token.env"),
                "IDENTITY_SERVICE=m1-seat", "IDENTITY_USERNAME=key.replacement.fixture",
                "IDENTITY_GRANTS=AUDIT_SUBMIT", "IDENTITY_APPLY=0")
                .directory(root.toFile()).redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw new IllegalStateException("Operator tool timed out");
        }
        process.getInputStream().readAllBytes();
        assertThat(process.exitValue()).as("operator command after key replacement").isZero();
    }
}
