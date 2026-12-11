package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fudan.csp.m3ticket.application.OutboxDispatchService;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import com.sun.net.httpserver.HttpExchange;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 用真实 HTTP 和 PostgreSQL 验证写回确认与查询边界。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class WritebackEffectHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static final AtomicInteger CALLS = new AtomicInteger();
    static final List<String> IMPACT_CALLS = new CopyOnWriteArrayList<>();
    static final List<String> KEYS = new CopyOnWriteArrayList<>();
    static final List<String> PAYLOADS = new CopyOnWriteArrayList<>();
    static volatile int affected = 2;
    static volatile List<Long> stillBlocked = List.of(91L);
    static volatile boolean unavailable;
    static volatile CountDownLatch entered, release;
    static final java.util.concurrent.ExecutorService SERVER_POOL = Executors.newCachedThreadPool();
    static final com.sun.net.httpserver.HttpServer WRITEBACK_SERVER = m1Server();
    static com.sun.net.httpserver.HttpServer m1Server() {
        try {
            var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
            server.setExecutor(SERVER_POOL);
            server.createContext("/room-blocks:block", exchange -> writeback(exchange, true));
            server.createContext("/room-blocks:release", exchange -> writeback(exchange, false));
            server.createContext("/room-blocks/maintenance-impact", exchange -> {
                IMPACT_CALLS.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                        + exchange.getRequestHeaders().getFirst("X-Caller-Service"));
                byte[] bytes = TicketFixture.JSON.writeValueAsBytes(Map.of(
                        "roomId", 7, "reservationCount", 3, "checkedAt", TicketFixture.NOW.toString()));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                int status = !"Bearer synthetic-service-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        ? 401 : unavailable ? 503 : 200;
                exchange.sendResponseHeaders(status, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.start();
            return server;
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired OutboxDispatchService dispatcher;
    @Autowired M3OutboxRepository outbox;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        IDENTITY.properties(registry);
        registry.add("m3.downstream.m1.service-token", () -> "synthetic-service-token");
        registry.add("m3.downstream.m1.base-url",
                () -> "http://localhost:" + WRITEBACK_SERVER.getAddress().getPort());
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
        registry.add("m3.audit.initial-delay-ms", () -> "3600000");
        registry.add("m3.escalation.initial-delay-ms", () -> "3600000");
    }
    @AfterAll static void stop() { WRITEBACK_SERVER.stop(0); IDENTITY.close(); SERVER_POOL.shutdownNow(); }
    @BeforeEach void clear() {
        entered = null; release = null; unavailable = false; affected = 2; stillBlocked = List.of(91L);
        CALLS.set(0); KEYS.clear(); PAYLOADS.clear(); IMPACT_CALLS.clear();
        jdbc.update("DELETE FROM m3_audit_outbox");
        TicketFixture.clear(jdbc);
    }

    @Test void req_m3_009_startImpactIsReadOnlyAndLimitedToAssignedRepairer() throws Exception {
        long id = dispatched();
        assertThat(impact(id, "13").getStatusCode().value()).isEqualTo(403);
        assertThat(IMPACT_CALLS).isEmpty();
        var result = impact(id, "12");
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getBody().path("reservationCount").asLong()).isEqualTo(3);
        assertThat(result.getBody().path("checkedAt").asText()).isEqualTo(TicketFixture.NOW.toString());
        assertThat(IMPACT_CALLS).containsExactly("GET /room-blocks/maintenance-impact?roomId=7 m3-ticket");
        unavailable = true;
        var fallback = impact(id, "12");
        assertThat(fallback.getStatusCode().value()).isEqualTo(200);
        assertThat(fallback.getBody().has("reservationCount")).isFalse();
        assertThat(fallback.getBody().has("checkedAt")).isFalse();
        assertThat(CALLS.get()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id=?", String.class, id))
                .isEqualTo("DISPATCHED");
        unavailable = false;
        ok(id, "start", Map.of());
        assertThat(impact(id, "12").getStatusCode().value()).isEqualTo(409);
    }

    private ResponseEntity<JsonNode> impact(long id, String subject) throws Exception {
        var headers = new HttpHeaders();
        headers.setBearerAuth(IDENTITY.token(subject));
        return http.exchange("/api/m3/v1/tickets/" + id + "/start-impact",
                HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    @Test void req_m3_009_confirmedBlockAndReleaseReplayEntireFirst200AfterSourceChanges() throws Exception {
        long id = dispatched();
        JsonNode start = ok(id, "start", Map.of());
        assertThat(start.path("downstream").path("affectedSeatCount").asInt()).isEqualTo(2);
        assertThat(effect(id, "BLOCK_ROOM")).isNotNull();
        affected = 999;
        String oldBlock = row(id, "BLOCK_ROOM");
        JsonNode startReplay = ok(id, "start", Map.of());
        assertReceipt(start, startReplay);
        assertThat(row(id, "BLOCK_ROOM")).isEqualTo(oldBlock);
        assertThat(CALLS.get()).isEqualTo(1);
        ok(id, "complete", Map.of("repairNote", "真实维修完成说明"));
        JsonNode accept = ok(id, "accept", Map.of());
        assertThat(accept.path("downstream").path("stillBlockedSeats").get(0).asLong()).isEqualTo(91);
        String oldRelease = row(id, "RELEASE_ROOM");
        stillBlocked = List.of(92L, 93L);
        assertReceipt(accept, ok(id, "accept", Map.of()));
        assertReceipt(start, ok(id, "start", Map.of()));
        assertThat(row(id, "RELEASE_ROOM")).isEqualTo(oldRelease);
        assertThat(CALLS.get()).isEqualTo(2);
        assertThat(KEYS).containsExactly("M3_MAINTENANCE:" + id + ":block", "M3_MAINTENANCE:" + id + ":release");
    }

    @Test void req_m3_009_pendingReplayBecomesStable200OnlyAfterWorkerConfirmation() throws Exception {
        long id = dispatched();
        unavailable = true;
        assertThat(request(id, "start", Map.of()).getStatusCode().value()).isEqualTo(202);
        assertThat(CALLS.get()).isEqualTo(3);
        assertThat(effect(id, "BLOCK_ROOM")).isNull();
        var pending = request(id, "start", Map.of());
        assertThat(pending.getStatusCode().value()).isEqualTo(202);
        assertThat(pending.getBody().path("details").path("pendingAction").asText()).isEqualTo("BLOCK_ROOM");
        assertThat(CALLS.get()).isEqualTo(3);
        unavailable = false;
        dispatcher.dispatchDue(TicketFixture.NOW.plusSeconds(1));
        JsonNode confirmed = ok(id, "start", Map.of());
        assertThat(confirmed.path("downstream").path("applied").asBoolean()).isTrue();
        assertThat(confirmed.path("downstream").path("affectedSeatCount").asInt()).isEqualTo(2);
        assertThat(confirmed.path("alreadyProcessed").asBoolean()).isTrue();
        affected = 888;
        assertThat(ok(id, "start", Map.of())).isEqualTo(confirmed);
        assertThat(CALLS.get()).isEqualTo(4);
        assertThat(KEYS.stream().distinct()).hasSize(1);
        assertThat(PAYLOADS.stream().distinct()).hasSize(1);
    }

    @Test void req_m3_009_oldSentWithoutEffectReturnsExplicitNullAndDoesNotTouchRowOrM1() throws Exception {
        long id = dispatched();
        unavailable = true;
        request(id, "start", Map.of());
        // 使用旧版本已发送记录作为测试夹具。
        jdbc.update("UPDATE m3_outbox SET status='SENT',sent_at=created_at WHERE ticket_id=? AND action='BLOCK_ROOM'", id);
        String before = row(id, "BLOCK_ROOM");
        int beforeCalls = CALLS.get();
        JsonNode replay = ok(id, "start", Map.of());
        assertThat(replay.has("downstream")).isTrue();
        assertThat(replay.get("downstream").isNull()).isTrue();
        assertThat(replay.path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(row(id, "BLOCK_ROOM")).isEqualTo(before);
        assertThat(CALLS.get()).isEqualTo(beforeCalls);
    }

    @Test void req_m3_009_markerFailureRollsBackSentAndEffectThenWorkerRecovers() throws Exception {
        long id = dispatched();
        jdbc.execute("CREATE FUNCTION fail_effect_marker() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " IF NEW.room_block_active THEN RAISE EXCEPTION 'synthetic marker failure'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER fail_effect_marker BEFORE UPDATE ON tickets FOR EACH ROW EXECUTE FUNCTION fail_effect_marker()");
        try {
            assertThat(request(id, "start", Map.of()).getStatusCode().value()).isEqualTo(202);
            assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id=? AND action='BLOCK_ROOM'",
                    String.class, id)).isEqualTo("PENDING");
            assertThat(effect(id, "BLOCK_ROOM")).isNull();
            assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id=?", Boolean.class, id)).isFalse();
        } finally {
            jdbc.execute("DROP TRIGGER fail_effect_marker ON tickets");
            jdbc.execute("DROP FUNCTION fail_effect_marker()");
        }
        dispatcher.dispatchDue(TicketFixture.NOW.plusSeconds(121));
        assertThat(effect(id, "BLOCK_ROOM")).isNotNull();
        assertThat(ok(id, "start", Map.of()).path("downstream").path("applied").asBoolean()).isTrue();
        assertThat(CALLS.get()).isEqualTo(2);
    }

    @Test void req_m3_009_concurrentReplayWhileHttpInFlightShows202ThenSameConfirmed200() throws Exception {
        long id = dispatched();
        entered = new CountDownLatch(1); release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> request(id, "start", Map.of()));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var pending = request(id, "start", Map.of());
            assertThat(pending.getStatusCode().value()).isEqualTo(202);
            assertThat(CALLS.get()).isEqualTo(1);
            release.countDown();
            var confirmed = first.get(4, TimeUnit.SECONDS);
            assertThat(confirmed.getStatusCode().value()).isEqualTo(200);
            assertReceipt(confirmed.getBody(), ok(id, "start", Map.of()));
            assertThat(CALLS.get()).isEqualTo(1);
        } finally {
            release.countDown(); pool.shutdownNow(); entered = null; release = null;
        }
    }

    @Test void req_m3_009_expiredHttpWorkerCannotStoreEffectOrSentOrMarker() throws Exception {
        long id = dispatched();
        entered = new CountDownLatch(1); release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> request(id, "start", Map.of()));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var newer = outbox.claimDue(TicketFixture.NOW.plusSeconds(121), 20);
            assertThat(newer.stream().filter(row -> row.ticketId() == id
                    && row.action().name().equals("BLOCK_ROOM"))).hasSize(1);
            release.countDown();
            assertThat(first.get(4, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(202);
            assertThat(effect(id, "BLOCK_ROOM")).isNull();
            assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id=? AND action='BLOCK_ROOM'",
                    String.class, id)).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id=?", Boolean.class, id)).isFalse();
            affected = 7;
            dispatcher.dispatchDue(TicketFixture.NOW.plusSeconds(242));
            assertThat(effect(id, "BLOCK_ROOM")).isNotNull();
            assertThat(ok(id, "start", Map.of()).path("downstream").path("affectedSeatCount").asInt()).isEqualTo(7);
            assertThat(CALLS.get()).isEqualTo(2);
        } finally {
            release.countDown(); pool.shutdownNow(); entered = null; release = null;
        }
    }

    @Test void req_m3_009_missingStoredCountCannotBecomeFabricatedSuccessfulEffect() throws Exception {
        long id = dispatched();
        unavailable = true;
        request(id, "start", Map.of());
        jdbc.update("UPDATE m3_outbox SET status='SENT',sent_at=created_at,"
                + "effect_result='{\"action\":\"BLOCK_ROOM\",\"applied\":true}'::jsonb"
                + " WHERE ticket_id=? AND action='BLOCK_ROOM'", id);
        int beforeCalls = CALLS.get();
        var replay = request(id, "start", Map.of());
        assertThat(replay.getStatusCode().value()).isEqualTo(500);
        assertThat(replay.getBody().path("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(replay.getBody().has("downstream")).isFalse();
        assertThat(CALLS.get()).isEqualTo(beforeCalls);
    }

    private long dispatched() throws Exception {
        var report = call("/tickets", Map.of("roomId", 7, "category", "LIGHTING",
                "description", "真实效果回执业务准备", "contactPhone", "13800000000"), "report");
        assertThat(report.getStatusCode().value()).isEqualTo(201);
        long id = report.getBody().path("ticketId").asLong();
        assertThat(call("/tickets/" + id + ":dispatch", Map.of("assigneeId", 12), "dispatch")
                .getStatusCode().value()).isEqualTo(200);
        return id;
    }
    private JsonNode ok(long id, String action, Object body) throws Exception {
        var response = request(id, action, body);
        assertThat(response.getStatusCode().value()).as(action + " " + response.getBody()).isEqualTo(200);
        return response.getBody();
    }
    private ResponseEntity<JsonNode> request(long id, String action, Object body) throws Exception {
        return call("/tickets/" + id + ":" + action, body, action);
    }
    private ResponseEntity<JsonNode> call(String path, Object body, String key) throws Exception {
        var headers = new HttpHeaders();
        headers.setBearerAuth(IDENTITY.token("12"));
        headers.set("Content-Type", "application/json"); headers.set("Idempotency-Key", "effect-" + key);
        return http.exchange("/api/m3/v1" + path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
    private void assertReceipt(JsonNode first, JsonNode replay) {
        ObjectNode a = first.deepCopy(), b = replay.deepCopy();
        a.remove("alreadyProcessed"); b.remove("alreadyProcessed");
        assertThat(b).isEqualTo(a);
        assertThat(replay.path("alreadyProcessed").asBoolean()).isTrue();
    }
    private String effect(long id, String action) {
        return jdbc.queryForObject("SELECT effect_result::text FROM m3_outbox WHERE ticket_id=? AND action=?", String.class, id, action);
    }
    private String row(long id, String action) {
        return jdbc.queryForObject("SELECT to_jsonb(o)::text FROM m3_outbox o WHERE ticket_id=? AND action=?", String.class, id, action);
    }
    private static void writeback(HttpExchange exchange, boolean block) throws java.io.IOException {
        PAYLOADS.add(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        KEYS.add(exchange.getRequestHeaders().getFirst("Idempotency-Key")); CALLS.incrementAndGet();
        int count = affected;
        List<Long> remaining = stillBlocked;
        if (entered != null) {
            entered.countDown();
            try { if (!release.await(4, TimeUnit.SECONDS)) throw new java.io.IOException("barrier timed out"); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new java.io.IOException(error); }
        }
        byte[] bytes = TicketFixture.JSON.writeValueAsBytes(block
                ? Map.of("affectedSeatCount", count, "alreadyApplied", false)
                : Map.of("restoredSeatCount", count, "stillBlockedSeats", remaining, "alreadyApplied", false));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(unavailable ? 503 : 200, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
