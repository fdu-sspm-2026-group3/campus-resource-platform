package com.fudan.csp.dnotify;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.InetSocketAddress;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.context.annotation.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Actual notification service/PG executes the same cloud CLI with test credentials. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"notify.scheduling.enabled=false", "spring.main.allow-bean-definition-overriding=true"})
@Testcontainers
@Import(CloudAcceptanceScriptTest.Metadata.class)
class CloudAcceptanceScriptTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    static final com.sun.net.httpserver.HttpServer IDENTITY_PROXY = identityProxy();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { ID.properties(r); }
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @LocalServerPort int port;
    @AfterAll static void stopIdentity() { IDENTITY_PROXY.stop(0); ID.server.stop(0); }

    @Test void req_d_013_cloudScriptRunsAgainstRealInboxAndRestoresPreferencesWithoutEmail() throws Exception {
        Path repo = Path.of(System.getProperty("user.dir")).toRealPath();
        while (!Files.isRegularFile(repo.resolve("Makefile"))) repo = Objects.requireNonNull(repo.getParent());
        Path folder = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "csp-notify-cloud-").toRealPath();
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        String original = "[\"EMAIL\",\"LOG\"]";
        jdbc.update("""
                INSERT INTO notify_channel_preference(user_id,channels,updated_at) VALUES (12,?::jsonb,now())
                ON CONFLICT(user_id) DO UPDATE SET channels=EXCLUDED.channels
                """, original);
        Path student = privateFile(folder, "student.json", Map.of("Authorization", "Bearer " + ID.token(12, null)));
        Path other = privateFile(folder, "other.json", Map.of("Authorization", "Bearer " + ID.token(13, null)));
        Path service = privateFile(folder, "service.json", Map.of("environment", "test", "service", "m1-seat",
                "id", 71, "accessToken", ID.token(71, "m1-seat")));
        String notify = "http://127.0.0.1:" + port;
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(notify + "/actuator/info")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        String commit = json.readTree(response.body()).path("git").path("commit").path("id").asText();
        assertThat(commit).matches("[0-9a-f]{40}");
        Path settings = privateFile(folder, "settings.json", Map.of("version", 1, "environment", "test",
                "testAccountsOnly", true, "testPreferencesExclusive", true, "expectedCommit", commit,
                "urls", Map.of("identity", "http://127.0.0.1:" + IDENTITY_PROXY.getAddress().getPort() + "/api/d/identity/v1",
                        "notify", notify + "/api/d/notify/v1"),
                "student", Map.of("userId", 12, "headersFile", student.toString()),
                "other", Map.of("userId", 13, "headersFile", other.toString()),
                "serviceTokenFile", service.toString()));
        Path state = folder.resolve("state.json");
        for (int repeat = 0; repeat < 2; repeat++) {
            Path log = privateFile(folder, "run-" + repeat + ".log", Map.of());
            var builder = new ProcessBuilder("make", "-f", "Makefile", "-f", "services/d-notify/notify-acceptance.mk",
                    "notify-acceptance-run", "PYTHON=" + System.getenv().getOrDefault("CSP_SCHEMA_PYTHON", "python3"))
                    .directory(repo.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
            builder.environment().put("NOTIFY_ACCEPTANCE_SETTINGS_FILE", settings.toString());
            builder.environment().put("NOTIFY_ACCEPTANCE_STATE_FILE", state.toString());
            var process = builder.start();
            boolean finished = process.waitFor(Duration.ofSeconds(60).toSeconds(), TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            assertThat(finished).isTrue();
            String output = Files.readString(log);
            assertThat(process.exitValue()).as(output).isZero();
            assertThat(output).contains("\"status\": \"PASSED\"").doesNotContain("Bearer ", "accessToken", "EMAIL");
        }
        var journal = json.readTree(Files.readString(state));
        assertThat(journal.path("phase").asText()).isEqualTo("complete");
        String message = journal.path("messageId").asText();
        assertThat(jdbc.queryForObject("SELECT channels::text FROM notify_channel_preference WHERE user_id=12", String.class))
                .isEqualTo("[\"EMAIL\", \"LOG\"]");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message WHERE biz_key=?", Integer.class,
                journal.path("operations").path("message").path("key").asText())).isEqualTo(1);
        var recipients = json.readTree(jdbc.queryForObject(
                "SELECT recipients::text FROM notify_message WHERE message_id=?", String.class, message));
        assertThat(recipients.size()).isEqualTo(1);
        assertThat(recipients.get(0).path("userId").asLong()).isEqualTo(12);
        assertThat(recipients.get(0).path("email").isNull()).isTrue();
        assertThat(recipients.get(0).path("wechatOpenId").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT channel FROM notify_message WHERE message_id=?", String.class, message))
                .isEqualTo("LOG");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message_read WHERE message_id=? AND user_id=12",
                Integer.class, message)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_delivery_attempt WHERE message_id=? AND channel!='LOG'",
                Integer.class, message)).isZero();
        assertThat(Files.readString(state)).doesNotContain("Authorization", "accessToken", ID.token(12, null));
    }

    private Path privateFile(Path folder, String name, Object value) throws Exception {
        Path file = folder.resolve(name);
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, json.writeValueAsString(value));
        return file;
    }
    private static com.sun.net.httpserver.HttpServer identityProxy() {
        try {
            var proxy = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            proxy.createContext("/api/d/identity/v1", exchange -> {
                String suffix = exchange.getRequestURI().getPath().substring("/api/d/identity/v1".length());
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + ID.server.getAddress().getPort() + suffix));
                for (String name : List.of("Authorization", "X-Caller-Service", "Content-Type"))
                    if (exchange.getRequestHeaders().getFirst(name) != null)
                        request.header(name, exchange.getRequestHeaders().getFirst(name));
                request.method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
                try {
                    var response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                    try (var out = exchange.getResponseBody()) { out.write(response.body()); }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    exchange.sendResponseHeaders(503, -1);
                } finally { exchange.close(); }
            });
            proxy.start();
            return proxy;
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }
    @TestConfiguration
    static class Metadata {
        // CI need not mutate its environment; the TCP suite separately rejects incorrect metadata.
        @Bean(name = "appInfoContributor")
        org.springframework.boot.actuate.info.InfoContributor testBuildMetadata() {
            return builder -> builder.withDetail("service", "d-notify")
                    .withDetail("git", Map.of("commit", Map.of("id", "a".repeat(40))));
        }
    }
}
