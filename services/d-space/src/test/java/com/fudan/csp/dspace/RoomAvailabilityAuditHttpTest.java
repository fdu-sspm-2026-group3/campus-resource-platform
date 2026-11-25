package com.fudan.csp.dspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Real HTTP on both sides, committed PostgreSQL rows, and independently restarted applications. */
@Testcontainers
class RoomAvailabilityAuditHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AdjustableClock CLOCK = new AdjustableClock();
    private static final AuditEndpoint HTTP = new AuditEndpoint();
    private static final String CREDENTIAL = "fixture-only-audit-credential";
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    private ConfigurableApplicationContext app;
    private JdbcTemplate jdbc;
    private long roomId;
    private String key;

    @BeforeEach void prepare() {
        CLOCK.time.set(Instant.parse("2026-11-18T00:00:00Z"));
        HTTP.calls.clear(); HTTP.accepted.clear(); HTTP.status.set(503); HTTP.dropAck.set(false);
        HTTP.slowResponses.set(false); HTTP.responseGate = new CountDownLatch(1);
        start(CREDENTIAL);
        jdbc = app.getBean(JdbcTemplate.class);
        roomId = jdbc.queryForObject("INSERT INTO room(name,location,department_id,capacity,active,floor,"
                + "visibility,created_at,updated_at) VALUES (?,'测试楼',12,60,true,2,'DEPARTMENT',?,?) RETURNING id",
                Long.class, "审计测试-" + UUID.randomUUID(), Timestamp.from(CLOCK.instant()), Timestamp.from(CLOCK.instant()));
        key = UUID.randomUUID().toString();
    }

    @AfterEach void finish() {
        HTTP.responseGate.countDown();
        if (app != null) app.close();
        // This class owns its Testcontainer. Preserve rows, but exclude them from the next case's delivery.
        if (jdbc != null) {
            try (var connection = java.sql.DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
                    var statement = connection.prepareStatement("UPDATE room_availability_audit_outbox SET deleted_at=?")) {
                statement.setTimestamp(1, Timestamp.from(CLOCK.instant())); statement.executeUpdate();
                try (var generic = connection.prepareStatement("UPDATE space_write_audit_outbox SET deleted_at=?")) {
                    generic.setTimestamp(1, Timestamp.from(CLOCK.instant())); generic.executeUpdate();
                }
            } catch (java.sql.SQLException e) { throw new IllegalStateException("Cannot isolate audit cases", e); }
        }
    }
    @AfterAll static void closeEndpoint() { HTTP.server.stop(0); HTTP.threads.shutdownNow(); }

    @Test void req_d_011_acceptedAuditUsesAuthenticatedContractAndIsMarkedDelivered() throws Exception {
        HTTP.status.set(202);
        JsonNode first = update();
        delivered();
        assertThat(HTTP.calls).hasSize(1);
        Call call = HTTP.calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.bearer()).isEqualTo("Bearer " + CREDENTIAL);
        assertThat(call.caller()).isEqualTo("d-space");
        assertThat(call.key()).isEqualTo(call.body().path("eventId").asText());
        assertThat(call.trace()).isEqualTo(call.body().path("requestId").asText());
        assertThat(call.body().path("service").asText()).isEqualTo("d-space");
        assertThat(call.body().path("actorId").asLong()).isEqualTo(17);
        assertThat(call.body().path("after").path("reason").asText()).isEqualTo("考试占用");
        assertThat(outbox().get("delivered_at")).isNotNull();
        assertThat(outbox().get("payload").toString()).doesNotContain(CREDENTIAL);
        assertThat(update()).isEqualTo(first);
        assertThat(HTTP.calls).hasSize(1);
    }

    @Test void req_d_011_unavailableAuditRetriesTwiceThenDefersWithoutBlockingTheRoom() throws Exception {
        update();
        eventually(() -> {
            assertThat(outbox().get("attempts")).isEqualTo(1);
            assertThat(HTTP.calls).hasSize(3);
        });
        var failed = outbox();
        assertThat(failed.get("status")).isEqualTo("PENDING");
        assertThat(failed.get("delivered_at")).isNull();
        assertThat(((Timestamp) failed.get("next_attempt_at")).toInstant())
                .isEqualTo(CLOCK.instant().plusSeconds(30));
        assertThat(jdbc.queryForObject("SELECT active FROM room WHERE id=?", Boolean.class, roomId)).isFalse();
        HTTP.status.set(202); CLOCK.time.updateAndGet(t -> t.plusSeconds(30));
        delivered();
        assertThat(HTTP.calls).hasSize(4);
        assertThat(HTTP.calls).extracting(Call::body).containsOnly(HTTP.calls.get(0).body());
        assertThat(HTTP.calls).extracting(Call::key).containsOnly(failed.get("event_id").toString());
        assertThat(HTTP.accepted).hasSize(1);
    }

    @Test void req_d_011_auditReadTimeoutLeavesTheBusinessChangeAndBoundedRetries() throws Exception {
        HTTP.slowResponses.set(true); update();
        eventually(Duration.ofSeconds(12), () -> {
            assertThat(outbox().get("attempts")).isEqualTo(1);
            assertThat(HTTP.calls).hasSize(3);
        });
        assertThat(outbox().get("status")).isEqualTo("PENDING");
        assertThat(outbox().get("delivered_at")).isNull();
        assertThat(jdbc.queryForObject("SELECT active FROM room WHERE id=?", Boolean.class, roomId)).isFalse();
    }

    @Test void req_d_011_forbiddenAuditIsRetainedWithoutImmediateRetry() throws Exception {
        HTTP.status.set(403); update();
        eventually(() ->
                assertThat(outbox().get("attempts")).isEqualTo(1));
        assertThat(HTTP.calls).hasSize(1);
        assertThat(outbox().get("status")).isEqualTo("PENDING");
        assertThat(outbox().get("delivered_at")).isNull();
    }

    @Test void req_d_011_http200DoesNotPretendReliableAuditAcceptance() throws Exception {
        HTTP.status.set(200); update();
        eventually(() ->
                assertThat(outbox().get("attempts")).isEqualTo(1));
        assertThat(HTTP.calls).hasSize(1);
        assertThat(outbox().get("status")).isEqualTo("PENDING");
        assertThat(outbox().get("delivered_at")).isNull();
    }

    @Test void req_d_011_committedAuditAndReplySurviveAnApplicationRestart() throws Exception {
        app.close(); start(""); jdbc = app.getBean(JdbcTemplate.class);
        JsonNode first = update();
        var original = outbox();
        assertThat(original.get("status")).isEqualTo("PENDING");
        app.close(); HTTP.status.set(202); start(CREDENTIAL); jdbc = app.getBean(JdbcTemplate.class);
        delivered();
        assertThat(outbox().get("event_id")).isEqualTo(original.get("event_id"));
        assertThat(outbox().get("payload")).isEqualTo(original.get("payload"));
        assertThat(update()).isEqualTo(first);
        assertThat(HTTP.calls).hasSize(1);
    }

    @Test void req_d_011_lostAcceptanceReplaysTheSameAuditIdentity() throws Exception {
        HTTP.status.set(202); HTTP.dropAck.set(true); update();
        delivered();
        assertThat(HTTP.calls.size()).isGreaterThanOrEqualTo(2);
        assertThat(HTTP.calls).extracting(Call::body).containsOnly(HTTP.calls.get(0).body());
        assertThat(HTTP.calls).extracting(Call::key).containsOnly(outbox().get("event_id").toString());
        assertThat(HTTP.accepted).hasSize(1);
    }

    @Test void req_d_011_missingAuditCredentialPreservesSuccessfulBusinessChange() throws Exception {
        app.close(); start(""); jdbc = app.getBean(JdbcTemplate.class);
        update();
        assertThat(outbox().get("status")).isEqualTo("PENDING");
        assertThat(outbox().get("attempts")).isEqualTo(0);
        assertThat(jdbc.queryForObject("SELECT active FROM room WHERE id=?", Boolean.class, roomId)).isFalse();
        assertThat(HTTP.calls).isEmpty();
    }

    @Test void req_d_011_softDeletedAuditIsNotDeliveredAfterRestart() throws Exception {
        app.close(); start(""); jdbc = app.getBean(JdbcTemplate.class); update();
        jdbc.update("UPDATE room_availability_audit_outbox SET deleted_at=? WHERE id=?",
                Timestamp.from(CLOCK.instant()), outbox().get("id"));
        app.close(); HTTP.status.set(202); start(CREDENTIAL); jdbc = app.getBean(JdbcTemplate.class);
        await().during(Duration.ofMillis(250)).atMost(Duration.ofSeconds(1))
                .untilAsserted(() -> assertThat(HTTP.calls).isEmpty());
        assertThat(outbox().get("status")).isEqualTo("PENDING");
        assertThat(outbox().get("deleted_at")).isNotNull();
    }

    @Test void req_d_011_concurrentSameKeyCommitsOnlyOneReceiptAndAudit() throws Exception {
        var threads = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        try {
            Callable<JsonNode> task = () -> { ready.countDown(); assertThat(start.await(3, TimeUnit.SECONDS)).isTrue(); return update(); };
            var a = threads.submit(task); var b = threads.submit(task);
            assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue(); start.countDown();
            assertThat(a.get(6, TimeUnit.SECONDS)).isEqualTo(b.get(6, TimeUnit.SECONDS));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_availability_receipt WHERE room_id=?",
                    Integer.class, roomId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_availability_audit_outbox o "
                    + "JOIN room_availability_receipt r ON r.id=o.receipt_id WHERE r.room_id=?", Integer.class, roomId)).isEqualTo(1);
        } finally { start.countDown(); threads.shutdownNow(); }
    }

    @Test void req_d_007_createdRoomAuditAnd201ReplyRecoverAfterRestart() throws Exception {
        app.close(); start(""); jdbc = app.getBean(JdbcTemplate.class);
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(HTTP.signer.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject("17").claim("permissions", List.of("SPACE_MANAGE"))
                        .expirationTime(Date.from(CLOCK.instant().plusSeconds(600))).build());
        token.sign(new RSASSASigner(HTTP.signer));
        int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/d/space/v1/rooms"))
                .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token.serialize())
                .header("Idempotency-Key", key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"审计创建\",\"location\":\"测试楼\",\"departmentId\":12,\"capacity\":60}")).build();
        var first = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(first.statusCode()).isEqualTo(201);
        long createdId = JSON.readTree(first.body()).path("roomId").longValue();
        var event = jdbc.queryForMap("SELECT o.* FROM space_write_audit_outbox o JOIN space_write_receipt r "
                + "ON r.id=o.receipt_id WHERE r.room_id=?", createdId);
        assertThat(event.get("status")).isEqualTo("PENDING");
        app.close(); HTTP.status.set(202); start(CREDENTIAL); jdbc = app.getBean(JdbcTemplate.class);
        eventually(() -> assertThat(jdbc.queryForObject("SELECT status FROM space_write_audit_outbox WHERE id=?",
                String.class, event.get("id"))).isEqualTo("DELIVERED"));
        assertThat(HTTP.calls).hasSize(1);
        assertThat(HTTP.calls.get(0).key()).isEqualTo(event.get("event_id").toString());
        assertThat(HTTP.calls.get(0).body().path("resourceId").asText()).isEqualTo(Long.toString(createdId));
        int restartedPort = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        var replayRequest = HttpRequest.newBuilder(request, (k, v) -> true)
                .uri(URI.create("http://127.0.0.1:" + restartedPort + "/api/d/space/v1/rooms")).build();
        var replay = CLIENT.send(replayRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(replay.body())).isEqualTo(JSON.readTree(first.body()));
        assertThat(HTTP.calls).hasSize(1);
    }

    private void start(String credential) {
        app = new SpringApplication(DSpaceApplication.class, TimeConfig.class).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=test",
                "--spring.datasource.url=" + PG.getJdbcUrl(), "--spring.datasource.username=" + PG.getUsername(),
                "--spring.datasource.password=" + PG.getPassword(),
                "--spring.security.oauth2.resourceserver.jwt.jwk-set-uri=" + HTTP.url() + "/jwks",
                "--dspace.d-identity.base-url=" + HTTP.url() + "/api/d/identity/v1",
                "--dspace.audit.token=" + credential, "--dspace.audit.scheduling-enabled=true",
                "--dspace.audit.poll-ms=50", "--dspace.audit.retry-seconds=30",
                "--logging.level.root=WARN", "--logging.level.com.fudan.csp=WARN");
    }

    private JsonNode update() throws Exception {
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(HTTP.signer.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject("17").claim("permissions", List.of("SPACE_MANAGE"))
                        .expirationTime(Date.from(CLOCK.instant().plusSeconds(600))).build());
        token.sign(new RSASSASigner(HTTP.signer));
        int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + "/api/d/space/v1/rooms/" + roomId + "/availability"))
                .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token.serialize())
                .header("Idempotency-Key", key).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"active\":false,\"reason\":\"考试占用\"}")).build();
        var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("room availability HTTP response").isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private Map<String, Object> outbox() {
        return jdbc.queryForMap("SELECT o.* FROM room_availability_audit_outbox o "
                + "JOIN room_availability_receipt r ON r.id=o.receipt_id WHERE r.room_id=?", roomId);
    }
    private void delivered() {
        eventually(() ->
                assertThat(outbox().get("status")).isEqualTo("DELIVERED"));
    }

    private static void eventually(org.awaitility.core.ThrowingRunnable assertion) {
        eventually(Duration.ofSeconds(4), assertion);
    }
    private static void eventually(Duration timeout, org.awaitility.core.ThrowingRunnable assertion) {
        try { await().atMost(timeout).untilAsserted(assertion); }
        catch (org.awaitility.core.ConditionTimeoutException e) {
            // Report an unmet behaviour assertion as a JUnit failure, retaining the real timeout and cause.
            throw new AssertionError("Audit behaviour did not complete: " + e.getMessage(), e);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfig {
        @Bean @Primary Clock auditClock() { return CLOCK; }
    }
    static class AdjustableClock extends Clock {
        final AtomicReference<Instant> time = new AtomicReference<>(Instant.parse("2026-11-18T00:00:00Z"));
        @Override public Instant instant() { return time.get(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
    record Call(String method, String bearer, String caller, String key, String trace, JsonNode body) {}
    static class AuditEndpoint {
        final HttpServer server;
        final RSAKey signer;
        final AtomicInteger status = new AtomicInteger(503);
        final AtomicBoolean dropAck = new AtomicBoolean();
        final AtomicBoolean slowResponses = new AtomicBoolean();
        volatile CountDownLatch responseGate = new CountDownLatch(1);
        final ExecutorService threads = Executors.newFixedThreadPool(4);
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final Set<String> accepted = ConcurrentHashMap.newKeySet();
        AuditEndpoint() {
            try {
                signer = new RSAKeyGenerator(2048).keyID("audit-http-test").generate();
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/jwks", exchange -> {
                    byte[] body = new JWKSet(signer.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (var output = exchange.getResponseBody()) { output.write(body); }
                });
                server.createContext("/api/d/identity/v1/authorize", exchange -> {
                    byte[] reply = "{\"allowed\":true,\"reason\":\"TEST\",\"matchedRoles\":[]}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, reply.length);
                    try (var output = exchange.getResponseBody()) { output.write(reply); }
                });
                server.createContext("/api/d/identity/v1/audit-events", exchange -> {
                    try {
                        JsonNode body = JSON.readTree(exchange.getRequestBody());
                        var headers = exchange.getRequestHeaders();
                        calls.add(new Call(exchange.getRequestMethod(), headers.getFirst("Authorization"),
                                headers.getFirst("X-Caller-Service"), headers.getFirst("Idempotency-Key"),
                                headers.getFirst("X-Request-Id"), body));
                        if (slowResponses.get()) {
                            try { responseGate.await(15, TimeUnit.SECONDS); }
                            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        }
                        int response = status.get();
                        if (response == 202) accepted.add(body.path("eventId").asText());
                        // Simulate durable receipt followed by a connection failure before the acknowledgement.
                        if (!dropAck.getAndSet(false)) exchange.sendResponseHeaders(response, -1);
                    } finally { exchange.close(); }
                });
                server.setExecutor(threads);
                server.start();
            } catch (Exception e) { throw new IllegalStateException("Cannot start audit HTTP fixture", e); }
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    }
}
