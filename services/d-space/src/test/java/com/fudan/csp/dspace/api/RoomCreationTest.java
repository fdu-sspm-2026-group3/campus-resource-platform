package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Requests own their transactions; failed writes cannot hide behind a test transaction rollback. */
@SpringBootTest(properties = {"dspace.audit.scheduling-enabled=false", "dspace.audit.token="})
@AutoConfigureMockMvc
@Testcontainers
class RoomCreationTest {
    private static final String BASE = "/api/d/space/v1/rooms";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final RSAKey KEY = signingKey();
    private static final HttpServer JWKS = jwks();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;
    private String name, key, admin, reader;

    @DynamicPropertySource static void identity(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://localhost:" + JWKS.getAddress().getPort() + "/jwks");
        registry.add("dspace.d-identity.base-url", () -> "http://localhost:" + JWKS.getAddress().getPort());
    }
    @AfterAll static void closeJwks() { JWKS.stop(0); }
    @BeforeEach void identityAndIntent() throws Exception {
        name = "创建测试-" + UUID.randomUUID(); key = UUID.randomUUID().toString();
        admin = token(17, List.of("SPACE_MANAGE"), List.of());
        reader = token(18, List.of(), List.of("STUDENT"));
    }

    @Test void req_d_007_environmentHasV4AndAuthenticatedQueries() throws Exception {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version='4' AND success",
                Integer.class)).isEqualTo(1);
        expect(mvc.perform(get(BASE).header("Authorization", "Bearer " + reader)).andReturn(), 200, null);
    }

    @Test void req_d_007_minimalCreateReturns201AndIsImmediatelyQueryable() throws Exception {
        int before = jdbc.queryForObject("SELECT count(*) FROM room", Integer.class);
        JsonNode created = expect(send(admin, key, body().toString()), 201, null);
        assertThat(created.path("roomId").isIntegralNumber()).isTrue();
        long id = created.path("roomId").longValue(); assertThat(id).isPositive();
        assertThat(created.path("name").asText()).isEqualTo(name);
        assertThat(created.path("location").asText()).isEqualTo("测试楼2层");
        assertThat(created.path("departmentId").longValue()).isEqualTo(12);
        assertThat(created.path("capacity").intValue()).isEqualTo(60);
        assertThat(created.path("active").booleanValue()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room", Integer.class)).isEqualTo(before + 1);
        var stored = jdbc.queryForMap("SELECT * FROM room WHERE id=?", id);
        assertThat(stored.get("visibility")).isEqualTo("DEPARTMENT");
        assertThat(stored.get("floor")).isNull();
        assertThat(stored.get("deleted_at")).isNull();
        assertThat(stored.get("created_at")).isNotNull();
        assertThat(stored.get("updated_at")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE room_id=?", Integer.class, id)).isZero();
        assertThat(read(id, "").path("name").asText()).isEqualTo(name);
        JsonNode opening = read(id, "/open-windows?date=2026-11-23");
        assertThat(opening.path("available").booleanValue()).isFalse();
        assertThat(opening.path("windows").size()).isZero();
    }

    @ParameterizedTest @NullSource @ValueSource(ints = {2})
    void req_d_007_explicitFloorAndCampusVisibilityAreStoredWithoutNullDepartment(Integer floor) throws Exception {
        ObjectNode request = body().put("visibility", "CAMPUS");
        if (floor == null) request.putNull("floor"); else request.put("floor", floor);
        long id = expect(send(admin, key, request.toString()),
                201, null).path("roomId").longValue();
        JsonNode room = read(id, "");
        if (floor == null) assertThat(room.path("floor").isNull()).isTrue();
        else assertThat(room.path("floor").intValue()).isEqualTo(floor);
        assertThat(room.path("visibility").asText()).isEqualTo("CAMPUS");
        assertThat(room.path("departmentId").longValue()).isEqualTo(12);
    }

    @Test void req_d_007_weeklyRulesAndDateExceptionsAreCreatedTogether() throws Exception {
        ObjectNode request = body();
        request.set("weeklyOpenWindows", JSON.readTree("[{\"dayOfWeek\":1,\"windows\":["
                + "{\"from\":\"08:00\",\"to\":\"12:00\"},{\"from\":\"14:00\",\"to\":\"24:00\"}]}]"));
        request.set("openWindowExceptions", JSON.readTree("["
                + "{\"date\":\"2026-11-16\",\"windows\":[],\"reason\":\"节假日关闭\"},"
                + "{\"date\":\"2026-11-17\",\"windows\":[{\"from\":\"09:00\",\"to\":\"11:00\"}],\"reason\":\"调整开放\"}]"));
        long id = expect(send(admin, key, request.toString()), 201, null).path("roomId").longValue();
        JsonNode regular = read(id, "/open-windows?date=2026-11-23");
        assertThat(regular.path("windows").size()).isEqualTo(2);
        assertThat(regular.path("windows").get(1).path("to").asText()).isEqualTo("24:00");
        assertThat(jdbc.queryForObject("SELECT max(end_minute) FROM room_weekly_open_window WHERE room_id=?",
                Integer.class, id)).isEqualTo(1440);
        JsonNode closed = read(id, "/open-windows?date=2026-11-16");
        assertThat(closed.path("available").booleanValue()).isFalse();
        assertThat(closed.path("windows").size()).isZero();
        assertThat(closed.path("exceptionReason").asText()).isEqualTo("节假日关闭");
        JsonNode override = read(id, "/open-windows?date=2026-11-17");
        assertThat(override.path("available").booleanValue()).isTrue();
        assertThat(override.path("windows").get(0).path("from").asText()).isEqualTo("09:00");
        assertThat(override.path("exceptionReason").asText()).isEqualTo("调整开放");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_open_exception WHERE room_id=?", Integer.class, id)).isEqualTo(2);
    }

    @Test void req_d_007_successPersists201ReceiptAndAuthenticatedAuditIntent() throws Exception {
        MvcResult result = send(admin, key, body().toString());
        JsonNode created = expect(result, 201, null);
        var receipts = receipts(); assertThat(receipts).hasSize(1);
        var receipt = receipts.get(0);
        assertThat(receipt.get("actor_id")).isEqualTo(17L);
        assertThat(receipt.get("response_status")).isEqualTo(201);
        assertThat(receipt.get("room_id")).isEqualTo(created.path("roomId").longValue());
        assertThat(receipt.get("request_hash").toString()).matches("[0-9a-f]{64}");
        assertThat(JSON.readTree(receipt.get("response_body").toString())).isEqualTo(created);
        var events = jdbc.queryForList("SELECT * FROM space_write_audit_outbox WHERE receipt_id=?", receipt.get("id"));
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("status")).isEqualTo("PENDING");
        JsonNode event = JSON.readTree(events.get(0).get("payload").toString());
        assertThat(event.path("eventId").asText()).isEqualTo(events.get(0).get("event_id").toString());
        assertThat(event.path("actorId").longValue()).isEqualTo(17);
        assertThat(event.path("actorType").asText()).isEqualTo("USER");
        assertThat(event.path("service").asText()).isEqualTo("d-space");
        assertThat(event.path("action").isTextual()).isTrue();
        assertThat(event.path("action").asText()).isNotBlank();
        assertThat(event.path("resourceType").isTextual()).isTrue();
        assertThat(event.path("resourceType").asText()).isNotBlank();
        assertThatCode(() -> java.time.Instant.parse(event.path("occurredAt").asText())).doesNotThrowAnyException();
        assertThat(event.path("resourceId").asText()).isEqualTo(created.path("roomId").asText());
        assertThat(event.path("requestId").asText()).isEqualTo(result.getResponse().getHeader("X-Request-Id"));
        assertThat(event.path("after").path("name").asText()).isEqualTo(name);
    }

    @Test void req_d_007_sameKeyReplays201WithoutChangingAnyPersistedRows() throws Exception {
        JsonNode first = expect(send(admin, key, body().toString()), 201, null);
        var before = snapshot();
        assertThat(expect(send(admin, key, body().toString()), 201, null)).isEqualTo(first);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test void req_d_007_propertyOrderDoesNotCreateADifferentIntent() throws Exception {
        JsonNode first = expect(send(admin, key, body().toString()), 201, null);
        var before = snapshot();
        ObjectNode reordered = JSON.createObjectNode().put("capacity", 60).put("departmentId", 12)
                .put("location", "测试楼2层").put("name", name);
        assertThat(expect(send(admin, key, reordered.toPrettyString()), 201, null)).isEqualTo(first);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test void req_d_007_changedBodyWithSameKeyConflictsWithoutNewRows() throws Exception {
        expect(send(admin, key, body().toString()), 201, null);
        var before = snapshot();
        expect(send(admin, key, body().put("capacity", 61).toString()), 409,
                "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test void req_d_007_keysAreIsolatedBetweenAuthenticatedActors() throws Exception {
        long first = expect(send(admin, key, body().toString()), 201, null).path("roomId").longValue();
        long second = expect(send(token(19, List.of("SPACE_ADMIN"), List.of()), key, body().put("name", name + "-另一管理员").toString()),
                201, null).path("roomId").longValue();
        assertThat(second).isNotEqualTo(first);
        assertThat(receipts()).hasSize(2).extracting(r -> r.get("actor_id")).containsExactly(17L, 19L);
    }

    @Test void req_d_007_distinctIntentsReceiveDistinctRoomIds() throws Exception {
        long first = expect(send(admin, key, body().toString()), 201, null).path("roomId").longValue();
        long second = expect(send(admin, UUID.randomUUID().toString(), body().put("name", name + "-另一教室").toString()), 201, null)
                .path("roomId").longValue();
        assertThat(second).isNotEqualTo(first);
        assertThat(read(first, "").path("name").asText()).isEqualTo(name);
        assertThat(read(second, "").path("name").asText()).isEqualTo(name + "-另一教室");
    }

    @Test void req_d_007_concurrentSameKeyCreatesOneRoomReceiptAndAudit() throws Exception {
        int before = jdbc.queryForObject("SELECT count(*) FROM room", Integer.class);
        var threads = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        try {
            Callable<MvcResult> task = () -> { ready.countDown();
                assertThat(start.await(3, TimeUnit.SECONDS)).isTrue(); return send(admin, key, body().toString()); };
            var a = threads.submit(task); var b = threads.submit(task);
            assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue(); start.countDown();
            assertThat(expect(a.get(8, TimeUnit.SECONDS), 201, null)).isEqualTo(expect(b.get(8, TimeUnit.SECONDS), 201, null));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room", Integer.class)).isEqualTo(before + 1);
            assertThat(receipts()).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM space_write_audit_outbox WHERE receipt_id=?",
                    Integer.class, receipts().get(0).get("id"))).isEqualTo(1);
        } finally { start.countDown(); threads.shutdownNow(); }
    }

    @Test void req_d_007_invalidRequestTraceCreatesNoRows() throws Exception {
        var before = snapshot();
        expect(mvc.perform(post(BASE).contentType("application/json").content(body().toString())
                .header("Authorization", "Bearer " + admin).header("Idempotency-Key", key)
                .header("X-Request-Id", "not-a-uuid")).andReturn(), 400, "INVALID_ARGUMENT");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test void req_d_007_anonymousCannotCreateAnyRows() throws Exception {
        var before = snapshot(); expect(send(null, key, body().toString()), 401, "UNAUTHENTICATED");
        assertThat(snapshot()).isEqualTo(before);
    }
    @Test void req_d_007_readerCannotCreateAnyRows() throws Exception {
        var before = snapshot(); expect(send(reader, key, body().toString()), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(snapshot()).isEqualTo(before);
    }
    @Test void req_d_007_roleNameCannotReplacePermissionCode() throws Exception {
        var before = snapshot();
        expect(send(token(19, List.of(), List.of("SPACE_ADMIN")), key, body().toString()), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest @MethodSource("invalidKeys")
    void req_d_007_invalidIdempotencyKeyCreatesNoRows(String value) throws Exception {
        var before = snapshot(); expect(send(admin, value, body().toString()), 400, "INVALID_ARGUMENT");
        assertThat(snapshot()).isEqualTo(before);
    }
    static Stream<String> invalidKeys() { return Stream.of(null, "", "x".repeat(129)); }

    @ParameterizedTest(name = "{index}: {0}") @MethodSource("invalidBodies")
    void req_d_007_invalidRequestCreatesNoPartialRoomOrRules(String label, String content) throws Exception {
        var before = snapshot(); expect(send(admin, key, content), 400, "INVALID_ARGUMENT");
        assertThat(snapshot()).as(label).isEqualTo(before);
    }

    static Stream<Arguments> invalidBodies() throws Exception {
        List<Arguments> cases = new ArrayList<>();
        for (String field : List.of("name", "location", "departmentId", "capacity")) {
            ObjectNode b = minimal("无效测试"); b.remove(field); cases.add(Arguments.of("missing " + field, b.toString()));
        }
        invalid(cases, "empty name", b -> b.put("name", ""));
        invalid(cases, "null name", b -> b.putNull("name"));
        invalid(cases, "long name", b -> b.put("name", "界".repeat(101)));
        invalid(cases, "empty location", b -> b.put("location", ""));
        invalid(cases, "long location", b -> b.put("location", "界".repeat(256)));
        invalid(cases, "zero department", b -> b.put("departmentId", 0));
        invalid(cases, "null department", b -> b.putNull("departmentId"));
        invalid(cases, "string department", b -> b.put("departmentId", "12"));
        invalid(cases, "zero capacity", b -> b.put("capacity", 0));
        invalid(cases, "null capacity", b -> b.putNull("capacity"));
        invalid(cases, "fractional capacity", b -> b.put("capacity", 1.5));
        invalid(cases, "string capacity", b -> b.put("capacity", "60"));
        invalid(cases, "zero floor", b -> b.put("floor", 0));
        invalid(cases, "unknown visibility", b -> b.put("visibility", "UNKNOWN"));
        invalid(cases, "caller actor field", b -> b.put("actorId", 999));
        invalid(cases, "undeclared active", b -> b.put("active", false));
        for (String raw : List.of("{", "[]", "null")) cases.add(Arguments.of("invalid root " + raw, raw));
        for (String raw : List.of("null", "[{\"dayOfWeek\":0,\"windows\":[]}]",
                "[{\"dayOfWeek\":1,\"windows\":[]},{\"dayOfWeek\":1,\"windows\":[]}]",
                "[{\"dayOfWeek\":1}]")) schedule(cases, "weeklyOpenWindows", raw);
        for (String windows : List.of("[{\"from\":\"24:00\",\"to\":\"24:00\"}]",
                "[{\"from\":\"08:00\",\"to\":\"24:01\"}]", "[{\"from\":\"08:00\",\"to\":\"08:00\"}]",
                "[{\"from\":\"23:00\",\"to\":\"01:00\"}]", "[{\"from\":\"8:00\",\"to\":\"10:00\"}]",
                "[{\"from\":\"08:00\",\"to\":\"12:00\"},{\"from\":\"11:00\",\"to\":\"13:00\"}]",
                "[{\"from\":\"14:00\",\"to\":\"16:00\"},{\"from\":\"08:00\",\"to\":\"10:00\"}]")) {
            schedule(cases, "weeklyOpenWindows", "[{\"dayOfWeek\":1,\"windows\":" + windows + "}]");
        }
        for (String raw : List.of("null", "[{\"date\":\"2026-02-30\",\"windows\":[],\"reason\":\"关闭\"}]",
                "[{\"date\":\"2026-11-16\",\"windows\":[]}]",
                "[{\"date\":\"2026-11-16\",\"reason\":\"调整\",\"windows\":[{\"from\":\"08:00\",\"to\":\"12:00\"},{\"from\":\"11:00\",\"to\":\"13:00\"}]}]",
                "[{\"date\":\"2026-11-16\",\"windows\":[],\"reason\":\" \"}]",
                "[{\"date\":\"2026-11-16\",\"windows\":[],\"reason\":\"关闭\"},"
                        + "{\"date\":\"2026-11-16\",\"windows\":[],\"reason\":\"重复日期\"}]")) {
            schedule(cases, "openWindowExceptions", raw);
        }
        return cases.stream();
    }
    private static void invalid(List<Arguments> cases, String label, Consumer<ObjectNode> change) {
        ObjectNode b = minimal("无效测试"); change.accept(b); cases.add(Arguments.of(label, b.toString()));
    }
    private static void schedule(List<Arguments> cases, String field, String raw) throws Exception {
        ObjectNode b = minimal("无效开放规则"); b.set(field, JSON.readTree(raw));
        cases.add(Arguments.of(field + " " + raw, b.toString()));
    }

    private ObjectNode body() { return minimal(name); }
    private static ObjectNode minimal(String name) {
        return JSON.createObjectNode().put("name", name).put("location", "测试楼2层").put("departmentId", 12).put("capacity", 60);
    }
    private List<Map<String, Object>> receipts() {
        return jdbc.queryForList("SELECT * FROM space_write_receipt WHERE operation='ROOM_CREATE' AND idempotency_key=? ORDER BY id", key);
    }
    private Map<String, List<Map<String, Object>>> snapshot() {
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        for (String table : List.of("room", "seat", "room_weekly_open_window", "room_open_exception",
                "room_open_exception_window", "room_availability_receipt", "room_availability_audit_outbox",
                "space_write_receipt", "space_write_audit_outbox")) {
            rows.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id"));
        }
        return rows;
    }
    private JsonNode read(long id, String suffix) throws Exception {
        return expect(mvc.perform(get(BASE + "/" + id + suffix).header("Authorization", "Bearer " + reader)).andReturn(), 200, null);
    }
    private MvcResult send(String token, String idempotency, String content) throws Exception {
        var request = post(BASE).contentType("application/json").content(content);
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (idempotency != null) request.header("Idempotency-Key", idempotency);
        return mvc.perform(request).andReturn();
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
    private String token(long actor, List<String> permissions, List<String> roles) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject(Long.toString(actor)).claim("permissions", permissions).claim("roles", roles)
                        .expirationTime(Date.from(clock.instant().plusSeconds(600))).build());
        jwt.sign(new RSASSASigner(KEY)); return jwt.serialize();
    }
    private static RSAKey signingKey() {
        try { return new RSAKeyGenerator(2048).keyID("room-create-test").generate(); }
        catch (Exception e) { throw new IllegalStateException("Cannot create test signing key", e); }
    }
    private static HttpServer jwks() {
        try {
            byte[] body = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) { output.write(body); }
            });
            server.createContext("/authorize", exchange -> {
                byte[] reply = "{\"allowed\":true,\"reason\":\"TEST\",\"matchedRoles\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                try (var output = exchange.getResponseBody()) { output.write(reply); }
            });
            server.start(); return server;
        } catch (Exception e) { throw new IllegalStateException("Cannot start test JWKS endpoint", e); }
    }
}
