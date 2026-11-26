package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;

/** Runs the independently packaged provider; never shares provider classes or SQL with M1 */
final class SpaceConsumerFixture implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String CONSUMER = "/api/d/space/v2/consumer";
    private final RSAKey signingKey;
    private final HttpServer identity, proxy;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final PostgreSQLContainer<?> providerDb = new PostgreSQLContainer<>("postgres:16-alpine");
    final List<Forwarded> forwarded = new CopyOnWriteArrayList<>();
    record Forwarded(String path, String bearer, String caller, String trace) {}
    private Process process;
    private String provider;

    SpaceConsumerFixture() {
        try {
            signingKey = new RSAKeyGenerator(2048).keyID("consumer-integration").generate();
            identity = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            identity.createContext("/jwks", exchange -> {
                byte[] bytes = new JWKSet(signingKey.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            identity.createContext("/authorize", exchange -> {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = "{\"allowed\":true,\"reason\":\"TEST\",\"matchedRoles\":[]}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            identity.start();
            proxy = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            proxy.createContext(CONSUMER, exchange -> {
                var headers = exchange.getRequestHeaders();
                forwarded.add(new Forwarded(exchange.getRequestURI().toString(), headers.getFirst("Authorization"),
                        headers.getFirst("X-Caller-Service"), headers.getFirst("X-Request-Id")));
                var request = HttpRequest.newBuilder(URI.create(provider + exchange.getRequestURI()))
                        .timeout(Duration.ofSeconds(3)).GET();
                for (String name : List.of("Authorization", "X-Caller-Service", "X-Request-Id")) {
                    if (headers.getFirst(name) != null) request.header(name, headers.getFirst(name));
                }
                try {
                    var response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                    try (var out = exchange.getResponseBody()) { out.write(response.body()); }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    exchange.sendResponseHeaders(503, -1);
                } finally { exchange.close(); }
            });
            proxy.start();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    void properties(DynamicPropertyRegistry registry) {
        startProvider();
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> identityBase() + "/jwks");
        registry.add("m1.d-space.base-url", () -> "http://localhost:" + proxy.getAddress().getPort() + CONSUMER);
        registry.add("m1.d-identity.base-url", this::identityBase);
        for (String feature : List.of("audit", "reminder", "checkin"))
            registry.add("m1." + feature + ".scheduling-enabled", () -> false);
    }

    private synchronized void startProvider() {
        if (process != null) return;
        try {
            String artifact = System.getenv("CSP_SPACE_TEST_JAR");
            if (artifact == null || artifact.isBlank()) {
                Path root = Path.of("").toAbsolutePath();
                while (root != null && !Files.isRegularFile(root.resolve("AGENTS.md"))) root = root.getParent();
                if (root != null) artifact = root.resolve("services/d-space/target/d-space-0.1.0-SNAPSHOT.jar").toString();
            }
            if (artifact == null || !Files.isRegularFile(Path.of(artifact)))
                throw new IllegalStateException("Build D-space via make build-java and set CSP_SPACE_TEST_JAR");
            providerDb.start();
            int port;
            try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
            provider = "http://localhost:" + port;
            Path log = Files.createTempDirectory("csp-space-consumer-").resolve("provider.log");
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-jar", artifact);
            var env = builder.environment();
            env.put("SPRING_PROFILES_ACTIVE", "dev");
            env.put("SERVER_PORT", Integer.toString(port));
            env.put("DB_URL", providerDb.getJdbcUrl());
            env.put("DB_USER", providerDb.getUsername());
            env.put("DB_PASSWORD", providerDb.getPassword());
            env.put("D_IDENTITY_JWKS_URI", identityBase() + "/jwks");
            env.put("D_IDENTITY_BASE_URL", identityBase());
            env.put("D_SPACE_AUDIT_SCHEDULING_ENABLED", "false");
            env.put("D_SPACE_AUDIT_TOKEN", "");
            process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (process.isAlive() && System.nanoTime() < deadline) {
                try {
                    var request = HttpRequest.newBuilder(URI.create(provider + "/actuator/health"))
                            .timeout(Duration.ofSeconds(1)).GET().build();
                    var health = http.send(request, HttpResponse.BodyHandlers.ofString());
                    if (health.statusCode() == 200 && "UP".equals(JSON.readTree(health.body()).path("status").asText()))
                        return;
                } catch (java.io.IOException ignored) { /* The JVM is still starting. */ }
                Thread.sleep(100);
            }
            throw new IllegalStateException("D-space failed to become healthy; inspect " + log);
        } catch (Exception e) {
            close();
            throw new IllegalStateException(e);
        }
    }

    String token(long department, boolean admin) throws Exception {
        Instant now = Clock.systemUTC().instant();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject("900").claim("departmentId", department)
                        .claim("permissions", admin ? List.of("SPACE_ADMIN") : List.of())
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(600))).build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    HttpResponse<String> call(String base, String method, String path, String body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token).header("X-Request-Id", "consumer-test");
        if (body != null) request.header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString());
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    HttpResponse<String> provider(String method, String path, String body, String token) throws Exception {
        return call(provider, method, path, body, token);
    }
    JsonNode expect(HttpResponse<String> response, int status) throws Exception {
        org.assertj.core.api.Assertions.assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }
    private String identityBase() { return "http://localhost:" + identity.getAddress().getPort(); }
    @Override public void close() {
        if (process != null) {
            process.destroy();
            try { if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); process.destroyForcibly(); }
        }
        providerDb.stop();
        proxy.stop(0);
        identity.stop(0);
    }
}
