package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.*;
import java.net.InetSocketAddress;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(CompleteWorkflowFixture.Time.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = "csp.room.workflow-scheduling-enabled=false")
abstract class CompleteWorkflowFixture {
    static final Instant NOW = Instant.parse("2026-11-25T02:00:00Z");
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicReference<Instant> INSTANT = new AtomicReference<>(NOW);
    static final RSAKey KEY = key();
    static final List<JsonNode> AUTH = new CopyOnWriteArrayList<>();
    static final List<String> WRITES = new CopyOnWriteArrayList<>();
    static volatile String denyPermission = "";
    static volatile long denySubject;
    static volatile int claimStatus = 200, eventStatus = 202;
    static volatile boolean loseResponse;
    static volatile String claimCode = "ROOM_TIME_CONFLICT";
    static volatile Object claimRoom = 7;
    static volatile String claimRef;
    static volatile String claimState = "ACTIVE";
    static volatile String notifyId = "ntf_http_fixture";
    static volatile String notifyBiz;
    static volatile String notifyState = "SENT";
    static volatile int notifyHttp = 202;
    static final HttpServer EXTERNAL = server();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean Clock workflowClock() {
            return new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return this; }
                public Instant instant() { return INSTANT.get(); }
            };
        }
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        String base = "http://127.0.0.1:" + EXTERNAL.getAddress().getPort();
        r.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/jwks");
        r.add("csp.identity.base-url", () -> base + "/identity");
        r.add("csp.room.space-base-url", () -> base + "/space");
        r.add("csp.room.m1-base-url", () -> base + "/m1");
        r.add("csp.room.notify-base-url", () -> base + "/notify");
        r.add("csp.room.service-token", () -> "test-m2-service");
        r.add("csp.room.outbox-scheduling-enabled", () -> "false");
    }
    @BeforeEach void resetComplete() {
        for (String table : List.of("m2_management_receipt", "m2_event_outbox", "m2_writeback_outbox",
                "booking_operation_receipt", "booking_submission_receipt", "approval_record",
                "cancellation_node", "approval_node", "room_booking", "approval_flow_receipt",
                "approval_flow_node", "approval_flow_version", "approval_rule_receipt",
                "approval_rule_node", "approval_rule", "approval_rule_version")) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, table))) {
                jdbc.update("DELETE FROM " + table);
            }
        }
        INSTANT.set(NOW); denyPermission = ""; denySubject = 0; claimStatus = 200; eventStatus = 202;
        loseResponse = false; AUTH.clear(); WRITES.clear();
        claimCode = "ROOM_TIME_CONFLICT"; claimRoom = 7; claimRef = null; claimState = "ACTIVE";
        notifyId = "ntf_http_fixture"; notifyBiz = null; notifyState = "SENT"; notifyHttp = 202;
        long flow = jdbc.queryForObject("INSERT INTO approval_flow_version(room_id,version_no,is_active)"
                + " VALUES(7,1,true) RETURNING id", Long.class);
        jdbc.update("INSERT INTO approval_flow_node(flow_version_id,level,approver_user_id) VALUES(?,1,20)", flow);
    }
    ResponseEntity<String> call(String path, HttpMethod method, long actor, String key, Object body) throws Exception {
        var headers = new HttpHeaders(); headers.setBearerAuth(token(actor));
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) headers.set("Idempotency-Key", key);
        return http.exchange("/api/m2/v2" + path, method, new HttpEntity<>(body, headers), String.class);
    }
    JsonNode ok(ResponseEntity<String> r, int status) throws Exception {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        return JSON.readTree(r.getBody());
    }
    void error(ResponseEntity<String> r, int status, String code) throws Exception {
        assertThat(ok(r, status).path("code").asText()).isEqualTo(code);
    }
    long submit(String key) throws Exception {
        return ok(call("/room-bookings", HttpMethod.POST, 10, key, Map.of("roomId", 7, "date", "2026-11-26",
                "timeFrom", "2026-11-26T09:00:00+08:00", "timeTo", "2026-11-26T10:00:00+08:00",
                "purpose", "课程讨论", "expectedAttendees", 2, "contactPhone", "00000000000")), 201)
                .path("bookingId").asLong();
    }
    ResponseEntity<String> action(long id, long actor, String action, String key, Object body) throws Exception {
        return call("/room-bookings/" + id + ":" + action, HttpMethod.POST, actor, key, body);
    }
    JsonNode detail(long id) throws Exception { return ok(call("/room-bookings/" + id, HttpMethod.GET, 10, null, null), 200); }
    Map<String, Object> rule(String type, String purpose, int priority, int min, int max, int... timeouts) {
        var nodes = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < timeouts.length; i++) nodes.add(Map.of("approverId", 20 + i, "timeoutMinutes", timeouts[i]));
        return Map.of("roomType", type, "purpose", purpose, "priority", priority,
                "minMinutes", min, "maxMinutes", max, "nodes", nodes);
    }
    JsonNode rules(String key, Object... rules) throws Exception {
        return ok(call("/approval-rules", HttpMethod.PUT, 99, key, Map.of("rules", List.of(rules))), 200);
    }
    static String token(long actor) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("complete").build(),
                new JWTClaimsSet.Builder().subject("" + actor).issueTime(Date.from(NOW.minusSeconds(10)))
                        .expirationTime(Date.from(NOW.plusSeconds(7200))).build());
        jwt.sign(new RSASSASigner(KEY)); return jwt.serialize();
    }
    static RSAKey key() {
        try { return new RSAKeyGenerator(2048).keyID("complete").generate(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    static HttpServer server() {
        try {
            var s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/jwks", e -> respond(e, 200, Map.of("keys", List.of(KEY.toPublicJWK().toJSONObject()))));
            s.createContext("/identity/authorize", e -> {
                JsonNode b = JSON.readTree(e.getRequestBody()); AUTH.add(b);
                boolean allowed = !denyPermission.equals(b.path("permission").asText()) && denySubject != b.path("subjectId").asLong()
                        && (!"IDENTITY_MANAGE".equals(b.path("permission").asText()) || b.path("subjectId").asLong() == 99);
                respond(e, 200, Map.of("allowed", allowed, "reason", allowed ? "ALLOWED" : "DENIED", "matchedRoles", List.of()));
            });
            s.createContext("/identity/configs", e -> respond(e, 200, Map.of("key", "m2.room.7.max-booking-minutes", "value", 240, "version", 1)));
            s.createContext("/space/rooms", e -> respond(e, 200,
                    Map.of("roomId", 7, "type", "CLASSROOM", "active", true, "name", "教学楼 701")));
            s.createContext("/m1/availability-check", e -> respond(e, 200, Map.of("roomId", 7, "bookable", true,
                    "conflicts", List.of(), "totalSeats", 2, "occupiedSeats", 0)));
            s.createContext("/m1/room-blocks", e -> {
                JsonNode b = JSON.readTree(e.getRequestBody());
                String path = e.getRequestURI().getPath(); WRITES.add(path + ":" + e.getRequestHeaders().getFirst("Idempotency-Key"));
                if (loseResponse) { e.close(); return; }
                if (path.endsWith(":release")) respond(e, 200, Map.of("restoredSeatCount", 2, "alreadyApplied", false));
                else if (claimStatus == 409) respond(e, 409, Map.of("code", claimCode, "message", "时段冲突",
                        "traceId", "11111111-1111-4111-8111-111111111111", "details", Map.of("roomId", 7)));
                else respond(e, claimStatus, Map.of("blockId", 1, "roomId", claimRoom, "affectedSeatCount", 2, "status", claimState,
                        "source", "M2_APPROVAL", "sourceRef", claimRef == null ? b.path("sourceRef").asText() : claimRef,
                        "alreadyApplied", false, "stateLogCount", 2));
            });
            s.createContext("/identity/audit-events", e -> { WRITES.add("audit:" + JSON.readTree(e.getRequestBody())); respond(e, eventStatus, Map.of("accepted", true)); });
            s.createContext("/notify/messages", e -> {
                var b = JSON.readTree(e.getRequestBody()); WRITES.add("notify:" + b);
                respond(e, eventStatus == 202 ? notifyHttp : eventStatus, Map.of(
                        "messageId", notifyId, "bizKey", notifyBiz == null ? b.path("bizKey").asText() : notifyBiz,
                        "status", notifyState, "templateCode", b.path("templateCode").asText(),
                        "channel", "LOG", "recipients", b.path("recipients"), "createdAt", NOW.toString()));
            });
            s.start(); return s;
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    static void respond(HttpExchange e, int status, Object body) throws java.io.IOException {
        try (e) {
            byte[] bytes = JSON.writeValueAsBytes(body);
            e.getResponseHeaders().set("Content-Type", "application/json");
            e.sendResponseHeaders(status, bytes.length); e.getResponseBody().write(bytes);
        }
    }
}
