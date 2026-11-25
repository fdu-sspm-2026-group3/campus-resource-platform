package com.fudan.csp.dspace.api;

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
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** G1-08 / REQ-D-011：只验证主数据开关，不读取 M1 数据库或替代其预约判断。 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Transactional
class RoomAvailabilityTest {
    private static final String BASE = "/api/d/space/v1/rooms/";
    private static final String TS = "TIMESTAMPTZ '2026-10-21 00:00:00+00'";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final RSAKey KEY = signingKey();
    private static final HttpServer JWKS = jwks();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;
    private long roomId;
    private String admin;
    private String reader;
    private String key;

    @DynamicPropertySource
    static void identity(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://localhost:" + JWKS.getAddress().getPort() + "/jwks");
        registry.add("dspace.d-identity.base-url", () -> "http://localhost:" + JWKS.getAddress().getPort());
    }
    @AfterAll static void closeJwks() { JWKS.stop(0); }

    @BeforeEach
    void fixture() throws Exception {
        // 每例只在 Testcontainers 的事务中准备夹具，回滚后不影响其他用例或演示库。
        roomId = jdbc.queryForObject("INSERT INTO room(name,location,department_id,capacity,active,floor,"
                + "visibility,created_at,updated_at) VALUES (?, '测试楼2层',12,60,true,2,'DEPARTMENT',"
                + TS + "," + TS + ") RETURNING id", Long.class, "可用性测试-" + UUID.randomUUID());
        jdbc.update("INSERT INTO seat(room_id,seat_no,power_socket_type,active,created_at,updated_at) "
                + "VALUES (?,'A01','FIXED',true," + TS + "," + TS + ")", roomId);
        jdbc.update("INSERT INTO room_weekly_open_window(room_id,day_of_week,start_minute,end_minute,"
                + "created_at,updated_at) VALUES (?,1,480,1320," + TS + "," + TS + ")", roomId);
        admin = token(17, List.of("SPACE_MANAGE"), List.of());
        reader = token(18, List.of(), List.of("STUDENT"));
        key = UUID.randomUUID().toString();
    }

    @Test
    void req_d_011_environmentAndAuthenticatedReadAreReady() throws Exception {
        assertThat(JSON.readTree(mvc.perform(get("/actuator/health")).andReturn()
                .getResponse().getContentAsString()).path("status").asText()).isEqualTo("UP");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history "
                + "WHERE version IN ('1','2') AND success", Integer.class)).isEqualTo(2);
        assertThat(JSON.readTree(mvc.perform(get(BASE + roomId).header("Authorization", "Bearer " + reader))
                .andReturn().getResponse().getContentAsString()).path("roomId").asLong()).isEqualTo(roomId);
    }

    @Test
    void req_d_011_adminCanDisableRoomAndReadNewState() throws Exception {
        JsonNode body = expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        assertThat(body.path("roomId").asLong()).isEqualTo(roomId);
        assertThat(body.path("active").asBoolean()).isFalse();
        assertThat(room().get("active")).isEqualTo(false);
        assertThat(room().get("deleted_at")).isNull();
        var read = mvc.perform(get(BASE + roomId).header("Authorization", "Bearer " + reader)).andReturn();
        assertThat(JSON.readTree(read.getResponse().getContentAsString()).path("active").asBoolean()).isFalse();
    }

    @Test
    void req_d_011_adminCanEnablePreviouslyDisabledRoom() throws Exception {
        jdbc.update("UPDATE room SET active=false WHERE id=?", roomId);
        JsonNode response = expect(send(roomId, admin, key, body(true, "考试结束")), 200, null);
        assertThat(response.path("active").asBoolean()).isTrue();
        assertThat(room().get("active")).isEqualTo(true);
    }

    @Test
    void req_d_011_anonymousIsRejectedWithoutChangingRoom() throws Exception {
        var before = room();
        expect(send(roomId, null, key, body(false, "考试占用")), 401, "UNAUTHENTICATED");
        assertThat(room()).isEqualTo(before);
    }

    @Test
    void req_d_011_missingPermissionIsRejectedWithoutChangingRoom() throws Exception {
        var before = room();
        expect(send(roomId, reader, key, body(false, "考试占用")), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(room()).isEqualTo(before);
    }

    @Test
    void req_d_011_roleNameCannotReplacePermissionCode() throws Exception {
        var before = room();
        String roleOnly = token(19, List.of(), List.of("SPACE_ADMIN"));
        expect(send(roomId, roleOnly, key, body(false, "考试占用")), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(room()).isEqualTo(before);
    }

    @Test
    void req_d_011_missingRoomUsesUnifiedNotFound() throws Exception {
        expect(send(Long.MAX_VALUE, admin, key, body(false, "考试占用")), 404, "RESOURCE_NOT_FOUND");
        assertThat(room().get("active")).isEqualTo(true);
    }

    @Test
    void req_d_011_deletedRoomIsNotRestored() throws Exception {
        jdbc.update("UPDATE room SET deleted_at=" + TS + " WHERE id=?", roomId);
        var before = room();
        expect(send(roomId, admin, key, body(true, "恢复开放")), 404, "RESOURCE_NOT_FOUND");
        assertThat(room()).isEqualTo(before);
    }

    @Test
    void req_d_011_idempotencyHeaderIsRequiredAndBounded() throws Exception {
        var before = room();
        for (String value : new String[]{null, "", "x".repeat(129)}) {
            expect(send(roomId, admin, value, body(false, "考试占用")), 400, "INVALID_ARGUMENT");
        }
        assertThat(room()).isEqualTo(before);
    }

    @Test
    void req_d_011_invalidBodyIsRejectedWithoutChangingRoom() throws Exception {
        var before = room();
        for (String value : List.of("{}", "{\"active\":false}", "{\"reason\":\"考试\"}",
                "{\"active\":null,\"reason\":\"考试\"}", "{\"active\":false,\"reason\":\"  \"}",
                "{\"active\":false,\"reason\":\"考试\",\"actorId\":999}", "{")) {
            expect(send(roomId, admin, UUID.randomUUID().toString(), value), 400, "INVALID_ARGUMENT");
        }
        assertThat(room()).isEqualTo(before);
    }

    @Test
    void req_d_011_invalidRoomIdentifierIsRejected() throws Exception {
        expect(send(0, admin, key, body(false, "考试占用")), 400, "INVALID_ARGUMENT");
        assertThat(room().get("active")).isEqualTo(true);
    }

    @Test
    void req_d_011_sameKeyAndRequestReplayOriginalResultWithoutUpdate() throws Exception {
        JsonNode first = expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        var stored = room();
        JsonNode replay = expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        assertThat(replay).isEqualTo(first);
        assertThat(room()).isEqualTo(stored);
    }

    @Test
    void req_d_011_sameKeyWithDifferentBodyConflictsWithoutUpdate() throws Exception {
        expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        var stored = room();
        expect(send(roomId, admin, key, body(true, "考试结束")), 409,
                "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(room()).isEqualTo(stored);
    }

    @Test
    void req_d_011_replayDoesNotUndoLaterAvailabilityChange() throws Exception {
        JsonNode first = expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        expect(send(roomId, admin, UUID.randomUUID().toString(), body(true, "考试结束")), 200, null);
        var afterLaterChange = room();
        assertThat(expect(send(roomId, admin, key, body(false, "考试占用")), 200, null)).isEqualTo(first);
        assertThat(room()).isEqualTo(afterLaterChange);
        assertThat(room().get("active")).isEqualTo(true);
    }

    @Test
    void req_d_011_disablingDoesNotRewriteSeatsOrOpeningRules() throws Exception {
        var seats = jdbc.queryForList("SELECT * FROM seat WHERE room_id=? ORDER BY id", roomId);
        var windows = jdbc.queryForList("SELECT * FROM room_weekly_open_window WHERE room_id=? ORDER BY id", roomId);
        expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        assertThat(jdbc.queryForList("SELECT * FROM seat WHERE room_id=? ORDER BY id", roomId)).isEqualTo(seats);
        assertThat(jdbc.queryForList("SELECT * FROM room_weekly_open_window WHERE room_id=? ORDER BY id", roomId))
                .isEqualTo(windows);
        var read = mvc.perform(get(BASE + roomId + "/open-windows?date=2026-11-16")
                .header("Authorization", "Bearer " + reader)).andReturn();
        JsonNode opening = JSON.readTree(read.getResponse().getContentAsString());
        assertThat(opening.path("available").asBoolean()).isTrue();
        assertThat(opening.path("windows").get(0).path("from").asText()).isEqualTo("08:00");
    }

    @Test
    void req_d_011_successPersistsTheOriginalResponseAndRequestFingerprint() throws Exception {
        JsonNode response = expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        var stored = receipts();
        assertThat(stored).hasSize(1);
        assertThat(stored.get(0).get("actor_id")).isEqualTo(17L);
        assertThat(stored.get(0).get("idempotency_key")).isEqualTo(key);
        assertThat(stored.get(0).get("request_hash").toString()).matches("[0-9a-f]{64}");
        assertThat(stored.get(0).get("response_status")).isEqualTo(200);
        assertThat(JSON.readTree(stored.get(0).get("response_body").toString())).isEqualTo(response);
        assertThat(stored.get(0).get("deleted_at")).isNull();
    }

    @Test
    void req_d_011_successPersistsAnAuditablePendingEvent() throws Exception {
        var earliest = clock.instant();
        MvcResult result = send(roomId, admin, key, body(false, "考试占用"));
        expect(result, 200, null);
        var stored = audits();
        assertThat(stored).hasSize(1);
        var event = stored.get(0);
        assertThat(event.get("receipt_id")).isEqualTo(receipts().get(0).get("id"));
        assertThat(event.get("status")).isEqualTo("PENDING");
        assertThat(event.get("attempts")).isEqualTo(0);
        assertThat(event.get("delivered_at")).isNull();
        JsonNode payload = JSON.readTree(event.get("payload").toString());
        assertThat(payload.path("eventId").asText()).isEqualTo(event.get("event_id").toString());
        assertThat(payload.path("service").asText()).isEqualTo("d-space");
        assertThat(payload.path("actorId").asLong()).isEqualTo(17L);
        assertThat(payload.path("actorType").asText()).isEqualTo("USER");
        assertThat(payload.path("action").asText()).isNotBlank();
        assertThat(payload.path("resourceType").asText()).isNotBlank();
        assertThat(payload.path("resourceId").asText()).isEqualTo(Long.toString(roomId));
        assertThat(payload.path("before").path("active").booleanValue()).isTrue();
        assertThat(payload.path("after").has("active")).isTrue();
        assertThat(payload.path("after").path("active").booleanValue()).isFalse();
        // AuditEvent 禁止顶层 reason；允许在 before/after 的扩展字段中记录原因。
        assertThat(List.of(payload.path("before").path("reason").asText(),
                payload.path("after").path("reason").asText())).contains("考试占用");
        assertThat(payload.has("reason")).isFalse();
        assertThat(payload.path("requestId").asText())
                .isEqualTo(result.getResponse().getHeader("X-Request-Id"));
        assertThat(UUID.fromString(payload.path("requestId").asText()).toString())
                .isEqualTo(payload.path("requestId").asText());
        assertThat(java.time.Instant.parse(payload.path("occurredAt").asText()))
                .isBetween(earliest, clock.instant());
    }

    @Test
    void req_d_011_replayLeavesPersistedReceiptAndAuditUnchanged() throws Exception {
        JsonNode first = expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        var receipt = receipts();
        var audit = audits();
        assertThat(receipt).hasSize(1);
        assertThat(audit).hasSize(1);
        assertThat(expect(send(roomId, admin, key, body(false, "考试占用")), 200, null)).isEqualTo(first);
        assertThat(receipts()).isEqualTo(receipt);
        assertThat(audits()).isEqualTo(audit);
    }

    @Test
    void req_d_011_jsonPropertyOrderDoesNotCreateASecondOperation() throws Exception {
        JsonNode first = expect(send(roomId, admin, key,
                "{\"active\":false,\"reason\":\"考试占用\"}"), 200, null);
        var receipt = receipts();
        var audit = audits();
        assertThat(expect(send(roomId, admin, key,
                "{ \"reason\":\"考试占用\", \"active\": false }"), 200, null)).isEqualTo(first);
        assertThat(receipts()).hasSize(1).isEqualTo(receipt);
        assertThat(audits()).hasSize(1).isEqualTo(audit);
    }

    @Test
    void req_d_011_changedReasonConflictsWithoutAnotherAuditEvent() throws Exception {
        expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        var receipt = receipts();
        var audit = audits();
        var before = room();
        expect(send(roomId, admin, key, body(false, "会议占用")), 409,
                "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(room()).isEqualTo(before);
        assertThat(receipts()).hasSize(1).isEqualTo(receipt);
        assertThat(audits()).hasSize(1).isEqualTo(audit);
    }

    @Test
    void req_d_011_sameActorCannotReuseKeyForAnotherRoom() throws Exception {
        long otherRoom = jdbc.queryForObject("INSERT INTO room(name,location,department_id,capacity,"
                + "active,created_at,updated_at) VALUES ('另一测试教室','测试楼',12,60,true,"
                + TS + "," + TS + ") RETURNING id", Long.class);
        var otherBefore = jdbc.queryForMap("SELECT * FROM room WHERE id=?", otherRoom);
        expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        var receipt = receipts();
        var audit = audits();
        expect(send(otherRoom, admin, key, body(false, "考试占用")), 409,
                "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(jdbc.queryForMap("SELECT * FROM room WHERE id=?", otherRoom)).isEqualTo(otherBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_availability_receipt WHERE room_id=?",
                Integer.class, otherRoom)).isZero();
        assertThat(receipts()).isEqualTo(receipt);
        assertThat(audits()).isEqualTo(audit);
    }

    @Test
    void req_d_011_idempotencyKeysAreIsolatedBetweenActors() throws Exception {
        expect(send(roomId, admin, key, body(false, "考试占用")), 200, null);
        String otherAdmin = token(19, List.of("SPACE_MANAGE"), List.of());
        JsonNode second = expect(send(roomId, otherAdmin, key, body(true, "考试结束")), 200, null);
        assertThat(second.path("active").asBoolean()).isTrue();
        assertThat(room().get("active")).isEqualTo(true);
        assertThat(receipts()).hasSize(2).extracting(r -> r.get("actor_id")).containsExactly(17L, 19L);
        assertThat(audits()).hasSize(2);
    }

    @Test
    void req_d_011_rejectedRequestsDoNotCreateReceiptsOrAuditEvents() throws Exception {
        expect(send(roomId, null, key, body(false, "考试占用")), 401, "UNAUTHENTICATED");
        assertThat(receipts()).isEmpty();
        assertThat(audits()).isEmpty();
        expect(send(roomId, reader, key, body(false, "考试占用")), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(receipts()).isEmpty();
        assertThat(audits()).isEmpty();
        expect(send(roomId, admin, key, "{}"), 400, "INVALID_ARGUMENT");
        assertThat(receipts()).isEmpty();
        assertThat(audits()).isEmpty();
    }

    private List<Map<String, Object>> receipts() {
        return jdbc.queryForList("SELECT * FROM room_availability_receipt WHERE room_id=? ORDER BY id", roomId);
    }

    private List<Map<String, Object>> audits() {
        return jdbc.queryForList("SELECT o.* FROM room_availability_audit_outbox o "
                + "JOIN room_availability_receipt r ON r.id=o.receipt_id WHERE r.room_id=? ORDER BY o.id", roomId);
    }

    private JsonNode expect(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        JsonNode response = JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        if (code != null) {
            assertThat(response.path("code").asText()).isEqualTo(code);
            assertThat(response.path("message").asText()).isNotBlank();
            assertThat(response.path("traceId").asText()).isEqualTo(result.getResponse().getHeader("X-Request-Id"));
        }
        return response;
    }

    private MvcResult send(long id, String token, String idempotency, String content) throws Exception {
        MockHttpServletRequestBuilder request = put(BASE + id + "/availability")
                .contentType("application/json").content(content);
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (idempotency != null) request.header("Idempotency-Key", idempotency);
        return mvc.perform(request).andReturn();
    }

    private Map<String, Object> room() { return jdbc.queryForMap("SELECT * FROM room WHERE id=?", roomId); }
    private String body(boolean active, String reason) throws Exception {
        return JSON.writeValueAsString(Map.of("active", active, "reason", reason));
    }
    private String token(long subject, List<String> permissions, List<String> roles) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject(Long.toString(subject))
                .claim("permissions", permissions).claim("roles", roles)
                .expirationTime(Date.from(clock.instant().plusSeconds(600))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(KEY));
        return jwt.serialize();
    }
    private static RSAKey signingKey() {
        try { return new RSAKeyGenerator(2048).keyID("availability-test").generate(); }
        catch (Exception e) { throw new IllegalStateException("Cannot create test signing key", e); }
    }
    private static HttpServer jwks() {
        try {
            byte[] body = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) { output.write(body); }
            });
            server.createContext("/authorize", exchange -> {
                byte[] reply = "{\"allowed\":true,\"reason\":\"TEST\",\"matchedRoles\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                try (var output = exchange.getResponseBody()) { output.write(reply); }
            });
            server.start();
            return server;
        } catch (Exception e) { throw new IllegalStateException("Cannot start test JWKS endpoint", e); }
    }
}
