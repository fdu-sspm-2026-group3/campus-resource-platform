package com.fudan.csp.m2room.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real M2 HTTP/database; only the three external services are HTTP fixtures. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(RoomBookingSubmissionTest.Time.class)
class RoomBookingSubmissionTest {
    static final Instant NOW = Instant.parse("2026-11-25T02:00:00Z");
    static final ObjectMapper JSON = new ObjectMapper();
    static final RSAKey KEY = key();
    static final List<String> CALLS = new CopyOnWriteArrayList<>();
    static volatile Object duration = 60;
    static volatile int configStatus = 200;
    static volatile int roomStatus = 200;
    static volatile int checkStatus = 200;
    static volatile boolean bookable = true;
    static volatile boolean allowed = true;
    static final HttpServer EXTERNAL = server();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean Clock submissionClock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + EXTERNAL.getAddress().getPort();
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/jwks");
        registry.add("csp.identity.base-url", () -> base + "/identity");
        registry.add("csp.room.space-base-url", () -> base + "/space");
        registry.add("csp.room.m1-base-url", () -> base + "/m1");
        registry.add("csp.room.service-token", () -> "test-m2-service-token");
    }

    @AfterAll static void stop() { EXTERNAL.stop(0); }

    @BeforeEach
    void reset() {
        for (String table : List.of("booking_submission_receipt", "approval_record", "approval_node",
                "room_booking", "approval_flow_node", "approval_flow_version")) jdbc.update("DELETE FROM " + table);
        duration = 60; configStatus = 200; roomStatus = 200; checkStatus = 200;
        bookable = true; allowed = true; CALLS.clear();
        Long flow = jdbc.queryForObject("INSERT INTO approval_flow_version(room_id,version_no,is_active)"
                + " VALUES (7,1,true) RETURNING id", Long.class);
        jdbc.update("INSERT INTO approval_flow_node(flow_version_id,level,approver_user_id) VALUES (?,1,2048)", flow);
    }

    @Test void req_m2_002_validSubmissionPersistsAtomicSnapshot() throws Exception {
        var response = submit("create", request());
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        JsonNode body = JSON.readTree(response.getBody());
        assertThat(body.path("status").asText()).isEqualTo("PENDING_L1");
        assertThat(body.path("applicantId").asLong()).isEqualTo(1024);
        assertThat(body.path("approvalChain").get(0).path("approverId").asLong()).isEqualTo(2048);
        assertThat(body.path("conflictCheck").path("bookable").asBoolean()).isTrue();
        assertThat(body.has("contactPhone")).isFalse();
        assertThat(response.getBody()).doesNotContain("00000000000");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
        assertThat(jdbc.queryForMap("SELECT duration_config_key, duration_config_version,"
                + " max_booking_minutes_at_submit FROM room_booking"))
                .containsEntry("duration_config_key", "m2.room.7.max-booking-minutes")
                .containsEntry("duration_config_version", 3L).containsEntry("max_booking_minutes_at_submit", 60);
        assertThat(jdbc.queryForObject("SELECT action FROM approval_record", String.class)).isEqualTo("SUBMITTED");
        assertThat(CALLS).contains("check:Bearer test-m2-service-token:m2-room");
    }

    @Test void req_m2_002_currentLimitControlsNewRequests() throws Exception {
        var twoHours = request(); twoHours.put("timeTo", "2026-11-26T11:00:00+08:00");
        reject(submit("long", twoHours), 400, "INVALID_ARGUMENT");
        duration = 120;
        assertThat(submit("long", twoHours).getStatusCode().value()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT max_booking_minutes_at_submit FROM room_booking",
                Integer.class)).isEqualTo(120);
    }

    @Test void req_m2_002_nonHourAndUnknownIdentityFieldsAreRejected() throws Exception {
        var body = request(); body.put("timeTo", "2026-11-26T09:45:00+08:00");
        reject(submit("fraction", body), 400, "INVALID_ARGUMENT");
        body = request(); body.put("applicantId", 9999);
        reject(submit("spoof", body), 400, "INVALID_ARGUMENT");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_002_missingOrInvalidConfigurationDoesNotCreateRows() throws Exception {
        configStatus = 404;
        reject(submit("missing", request()), 503, "UPSTREAM_UNAVAILABLE");
        configStatus = 200;
        for (Object value : List.of(59, "60", 60.5, 2147483648L)) {
            duration = value;
            reject(submit("bad-config", request()), 503, "UPSTREAM_UNAVAILABLE");
        }
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_003_missingFlowIsNotSilentlyAssigned() throws Exception {
        jdbc.update("UPDATE approval_flow_version SET is_active=false");
        reject(submit("no-flow", request()), 409, "APPROVAL_CHAIN_NOT_CONFIGURED");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_006_conflictOrUnavailableM1DoesNotCreateRows() throws Exception {
        bookable = false;
        reject(submit("conflict", request()), 409, "ROOM_TIME_CONFLICT");
        checkStatus = 503;
        reject(submit("unavailable", request()), 503, "UPSTREAM_UNAVAILABLE");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_002_unknownRoomDoesNotCreateRows() throws Exception {
        roomStatus = 404;
        reject(submit("room-missing", request()), 404, "RESOURCE_NOT_FOUND");
        assertThat(counts()).containsOnly(0L);
    }

    @Test void req_m2_002_replayPreservesResponseDespiteChangedDependencies() throws Exception {
        var first = submit("replay", request());
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        configStatus = 404; roomStatus = 404; checkStatus = 503;
        jdbc.update("UPDATE approval_flow_node SET approver_user_id=4096");
        CALLS.clear();
        var replay = submit("replay", request());
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(JSON.readTree(replay.getBody())).isEqualTo(JSON.readTree(first.getBody()));
        assertThat(CALLS).containsExactly("authorize");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
    }

    @Test void req_m2_002_sameKeyDifferentBodyIsConflict() throws Exception {
        assertThat(submit("reuse", request()).getStatusCode().value()).isEqualTo(201);
        var changed = request(); changed.put("purpose", "不同的申请用途");
        reject(submit("reuse", changed), 409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
    }

    @Test void req_m2_001_replayStillRequiresCurrentPermission() throws Exception {
        assertThat(submit("revoked", request()).getStatusCode().value()).isEqualTo(201);
        allowed = false;
        reject(submit("revoked", request()), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
    }

    @Test void req_m2_002_concurrentSameKeyCreatesOneBooking() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        try {
            var work = new ArrayList<java.util.concurrent.Future<ResponseEntity<String>>>();
            for (int i = 0; i < 4; i++) work.add(executor.submit(() -> submit("concurrent", request())));
            JsonNode first = null;
            for (var future : work) {
                var result = future.get(20, TimeUnit.SECONDS);
                assertThat(result.getStatusCode().value()).isEqualTo(201);
                JsonNode body = JSON.readTree(result.getBody());
                if (first == null) first = body;
                assertThat(body).isEqualTo(first);
            }
            assertThat(counts()).containsExactly(1L, 1L, 1L, 1L);
        } finally { executor.shutdownNow(); }
    }

    @Test void req_m2_002_receiptFailureRollsBackEntireSubmission() throws Exception {
        jdbc.execute("ALTER TABLE booking_submission_receipt ADD CONSTRAINT test_reject_receipt CHECK (false)");
        try {
            reject(submit("rollback", request()), 500, "INTERNAL_ERROR");
            assertThat(counts()).containsOnly(0L);
        } finally { jdbc.execute("ALTER TABLE booking_submission_receipt DROP CONSTRAINT test_reject_receipt"); }
    }

    private Map<String, Object> request() {
        return new LinkedHashMap<>(Map.of("roomId", 7, "date", "2026-11-26",
                "timeFrom", "2026-11-26T09:00:00+08:00", "timeTo", "2026-11-26T10:00:00+08:00",
                "purpose", "课程小组讨论", "expectedAttendees", 2, "contactPhone", "00000000000"));
    }

    private ResponseEntity<String> submit(String key, Map<String, Object> body) throws Exception {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token());
        headers.set("Idempotency-Key", key);
        return http.postForEntity("/api/m2/v1/room-bookings", new HttpEntity<>(body, headers), String.class);
    }

    private void reject(ResponseEntity<String> result, int status, String code) throws Exception {
        assertThat(result.getStatusCode().value()).isEqualTo(status);
        JsonNode body = JSON.readTree(result.getBody());
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("traceId").asText()).isNotBlank();
        assertThat(result.getBody()).doesNotContain("00000000000", "test-m2-service-token");
    }

    private List<Long> counts() {
        return List.of("room_booking", "approval_node", "approval_record", "booking_submission_receipt")
                .stream().map(table -> jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class)).toList();
    }

    private static String token() throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("submission").build(),
                new JWTClaimsSet.Builder().subject("1024").issueTime(Date.from(NOW.minusSeconds(10)))
                        .expirationTime(Date.from(NOW.plusSeconds(3600))).build());
        jwt.sign(new RSASSASigner(KEY));
        return jwt.serialize();
    }

    private static RSAKey key() {
        try { return new RSAKeyGenerator(2048).keyID("submission").generate(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/jwks", e -> respond(e, 200, Map.of("keys", List.of(KEY.toPublicJWK().toJSONObject()))));
            server.createContext("/identity/authorize", e -> {
                CALLS.add("authorize");
                respond(e, 200, Map.of("allowed", allowed, "reason", allowed ? "ALLOWED" : "DENIED",
                        "matchedRoles", List.of()));
            });
            server.createContext("/identity/configs/", e -> {
                CALLS.add("config");
                respond(e, configStatus, Map.of("key", "m2.room.7.max-booking-minutes",
                        "value", duration, "version", 3));
            });
            server.createContext("/space/rooms/7", e -> {
                CALLS.add("room"); respond(e, roomStatus, Map.of("roomId", 7, "name", "测试教室",
                        "location", "测试楼", "departmentId", 12, "capacity", 2, "active", true));
            });
            server.createContext("/m1/availability-check", e -> {
                CALLS.add("check:" + e.getRequestHeaders().getFirst("Authorization") + ":"
                        + e.getRequestHeaders().getFirst("X-Caller-Service"));
                respond(e, checkStatus, Map.of("roomId", 7, "bookable", bookable,
                        "conflicts", List.of(), "totalSeats", 2, "occupiedSeats", 0));
            });
            server.start(); return server;
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    private static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
