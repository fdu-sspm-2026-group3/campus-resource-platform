package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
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

/** Real socket HTTP, RSA JWT and PostgreSQL; only downstream services are HTTP fixtures. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class M3CloseoutHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static final Set<Long> ELIGIBLE = ConcurrentHashMap.newKeySet();
    static final List<JsonNode> AUTHORIZATIONS = new CopyOnWriteArrayList<>();
    static volatile boolean manager = true;
    static volatile boolean identityAvailable = true;
    static volatile boolean auditAccepted = false;
    static final List<JsonNode> AUDITS = new CopyOnWriteArrayList<>();
    static final List<String> AUDIT_KEYS = new CopyOnWriteArrayList<>();
    static final List<String> ROOM_REQUESTS = new CopyOnWriteArrayList<>();
    static volatile boolean roomAccepted = false;
    static {
        IDENTITY.server.removeContext("/authorize");
        IDENTITY.server.createContext("/authorize", exchange -> {
            JsonNode body = TicketFixture.JSON.readTree(exchange.getRequestBody());
            AUTHORIZATIONS.add(body);
            String permission = body.path("permission").asText();
            boolean allowed = "TICKET_MANAGE".equals(permission) ? manager
                    : "TICKET_REPAIR".equals(permission) ? ELIGIBLE.contains(body.path("subjectId").asLong()) : true;
            respond(exchange, identityAvailable ? 200 : 503,
                    Map.of("allowed", allowed, "reason", "CURRENT", "matchedRoles", List.of()));
        });
        IDENTITY.server.createContext("/audit-events", exchange -> {
            AUDITS.add(TicketFixture.JSON.readTree(exchange.getRequestBody()));
            AUDIT_KEYS.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            assertThat(exchange.getRequestHeaders().getFirst("X-Caller-Service")).isEqualTo("m3-ticket");
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer synthetic-service-token");
            respond(exchange, auditAccepted ? 202 : 403, Map.of("code", "CURRENT_AUDIT_SUBMIT_REQUIRED"));
        });
        IDENTITY.server.createContext("/room-blocks:block", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            ROOM_REQUESTS.add("BLOCK:" + exchange.getRequestHeaders().getFirst("Idempotency-Key") + ":" + body);
            respond(exchange, roomAccepted ? 200 : 503, Map.of("affectedSeatCount", 2, "alreadyProcessed", false));
        });
        IDENTITY.server.createContext("/room-blocks:release", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            ROOM_REQUESTS.add("RELEASE:" + exchange.getRequestHeaders().getFirst("Idempotency-Key") + ":" + body);
            respond(exchange, roomAccepted ? 200 : 503,
                    Map.of("restoredSeatCount", 2, "stillBlockedSeats", List.of(), "alreadyProcessed", false));
        });
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository outbox;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        IDENTITY.properties(registry);
        registry.add("m3.identity.service-token", () -> "synthetic-service-token");
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
        registry.add("m3.escalation.initial-delay-ms", () -> "3600000");
        registry.add("m3.audit.initial-delay-ms", () -> "3600000");
        registry.add("m3.downstream.m1.base-url", () -> "http://localhost:" + IDENTITY.server.getAddress().getPort());
        registry.add("m3.downstream.m1.service-token", () -> "synthetic-service-token");
    }
    @AfterAll static void stop() { IDENTITY.close(); }
    @BeforeEach void prepare() {
        for (String table : List.of("m3_admin_receipts", "m3_recovery_log", "m3_audit_outbox", "m3_repairers")) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, table))) {
                jdbc.update("DELETE FROM " + table);
            }
        }
        TicketFixture.clear(jdbc);
        manager = true; identityAvailable = true; ELIGIBLE.clear(); ELIGIBLE.addAll(Set.of(12L, 41L, 42L));
        AUTHORIZATIONS.clear();
        auditAccepted = false; AUDITS.clear(); AUDIT_KEYS.clear();
        roomAccepted = false; ROOM_REQUESTS.clear();
    }

    @Test void req_m3_002_coveragePersistsAndRequiresCurrentManagement() throws Exception {
        var saved = coverage(41, true, List.of("LIGHTING"), List.of(7), "coverage");
        assertThat(saved.getStatusCode().value()).isEqualTo(200);
        assertThat(saved.getBody().path("userId").asLong()).isEqualTo(41);
        var replay = coverage(41, true, List.of("LIGHTING"), List.of(7), "coverage");
        assertThat(replay.getBody()).isEqualTo(saved.getBody());
        assertThat(coverage(41, true, List.of("NETWORK"), List.of(7), "coverage").getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_repairers", Integer.class)).isEqualTo(1);
        manager = false;
        assertThat(coverage(42, true, List.of("LIGHTING"), List.of(7), "revoked").getStatusCode().value()).isEqualTo(403);
        assertThat(call("GET", "/repairers", null, null).getStatusCode().value()).isEqualTo(403);
    }

    @Test void req_m3_002_recommendationIntersectsCategoryRoomAndCurrentQualification() throws Exception {
        assertThat(coverage(41, true, List.of("LIGHTING"), List.of(7), "a").getStatusCode().value()).isEqualTo(200);
        assertThat(coverage(42, true, List.of("NETWORK"), List.of(7), "b").getStatusCode().value()).isEqualTo(200);
        long id = report();
        var candidates = call("GET", "/tickets/" + id + "/candidates", null, null);
        assertThat(candidates.getStatusCode().value()).isEqualTo(200);
        assertThat(candidates.getBody().path("items")).hasSize(1);
        assertThat(candidates.getBody().path("items").get(0).path("userId").asLong()).isEqualTo(41);
        assertThat(AUTHORIZATIONS).anySatisfy(body -> {
            assertThat(body.path("subjectId").asLong()).isEqualTo(41);
            assertThat(body.path("permission").asText()).isEqualTo("TICKET_REPAIR");
        });
        ELIGIBLE.remove(41L);
        assertThat(call("GET", "/tickets/" + id + "/candidates", null, null).getBody().path("items")).isEmpty();
        assertThat(coverage(41, true, List.of("LIGHTING"), List.of(7), "no-role-bypass").getStatusCode().value()).isEqualTo(403);
        identityAvailable = false;
        assertThat(call("GET", "/tickets/" + id + "/candidates", null, null).getStatusCode().value()).isEqualTo(503);
    }

    @Test void req_m3_002_autoDispatchRejectsEmptyAndAmbiguousThenReplaysUniqueReceipt() throws Exception {
        long id = report();
        assertThat(auto(id, "none").getStatusCode().value()).isEqualTo(409);
        assertThat(coverage(41, true, List.of("LIGHTING"), List.of(7), "a").getStatusCode().value()).isEqualTo(200);
        assertThat(coverage(42, true, List.of("LIGHTING"), List.of(7), "b").getStatusCode().value()).isEqualTo(200);
        assertThat(auto(id, "ambiguous").getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id=?", Long.class, id)).isNull();
        coverage(42, false, List.of("LIGHTING"), List.of(7), "disable");
        var first = auto(id, "unique");
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        ELIGIBLE.clear();
        var replay = auto(id, "unique");
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().path("occurredAt")).isEqualTo(first.getBody().path("occurredAt"));
        assertThat(replay.getBody().path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id=?", Long.class, id)).isEqualTo(41);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id=? AND action='DISPATCH'",
                Integer.class, id)).isEqualTo(1);
    }

    @Test void req_m3_009_auditSnapshotIsAtomicMinimalAndStableAcrossBusinessReplay() throws Exception {
        long id = report();
        var rows = jdbc.queryForList("SELECT payload::text FROM m3_audit_outbox", String.class);
        assertThat(rows).hasSize(1);
        JsonNode first = TicketFixture.JSON.readTree(rows.get(0));
        assertThat(first.path("requestId").asText()).isEqualTo("10000000-0000-4000-8000-000000000001");
        assertThat(first.path("service").asText()).isEqualTo("m3-ticket");
        assertThat(first.path("actorId").asLong()).isEqualTo(12);
        assertThat(first.path("after").path("status").asText()).isEqualTo("REPORTED");
        assertThat(first.toString()).doesNotContain("13800000000", "照明设备出现故障", "contactPhone", "images");
        report();
        assertThat(jdbc.queryForList("SELECT payload::text FROM m3_audit_outbox", String.class)).isEqualTo(rows);
        jdbc.execute("ALTER TABLE m3_audit_outbox ADD CONSTRAINT test_no_audit CHECK (false) NOT VALID");
        try {
            var failed = call("POST", "/tickets/" + id + ":dispatch", Map.of("assigneeId", 41), "atomic-dispatch");
            assertThat(failed.getStatusCode().value()).isEqualTo(500);
            assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id=?", String.class, id)).isEqualTo("REPORTED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id=? AND action='DISPATCH'",
                    Integer.class, id)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox", Integer.class)).isZero();
        } finally { jdbc.execute("ALTER TABLE m3_audit_outbox DROP CONSTRAINT test_no_audit"); }
    }

    @Test void req_m3_009_asyncAuditHonorsCurrentServiceGrantAndReusesOriginalEvent() throws Exception {
        report();
        assertThat(AUDITS).isEmpty();
        runAudit(TicketFixture.NOW.plusSeconds(1));
        assertThat(jdbc.queryForObject("SELECT status FROM m3_audit_outbox", String.class)).isEqualTo("PENDING");
        assertThat(AUDITS).hasSize(1);
        auditAccepted = true;
        runAudit(TicketFixture.NOW.plusSeconds(30));
        assertThat(jdbc.queryForObject("SELECT status FROM m3_audit_outbox", String.class)).isEqualTo("SENT");
        assertThat(AUDITS).hasSize(2);
        assertThat(AUDITS.get(0)).isEqualTo(AUDITS.get(1));
        assertThat(AUDIT_KEYS).containsOnly(AUDITS.get(0).path("eventId").asText());
    }

    private void runAudit(java.time.Instant now) throws Exception {
        assertThat(context.containsBean("ticketAuditDispatcher")).as("审计后台必须真实实现").isTrue();
        var dispatcher = context.getBean("ticketAuditDispatcher");
        dispatcher.getClass().getMethod("dispatchDue", java.time.Instant.class).invoke(dispatcher, now);
    }

    @Test void req_x_007_deadRecoveryPreservesPayloadAndKeyAndInvalidatesOldClaim() throws Exception {
        long ticket = report();
        call("POST", "/tickets/" + ticket + ":dispatch", Map.of("assigneeId", 12), "dispatch");
        call("POST", "/tickets/" + ticket + ":start", Map.of(), "start");
        long id = jdbc.queryForObject("SELECT id FROM m3_outbox WHERE ticket_id=? AND action='BLOCK_ROOM'", Long.class, ticket);
        var old = outbox.claimDue(TicketFixture.NOW.plusSeconds(1), 200).stream().filter(r -> r.id() == id).findFirst().orElseThrow();
        outbox.markDead(old, "failed", TicketFixture.NOW.plusSeconds(2));
        var snapshot = jdbc.queryForMap("SELECT payload,idempotency_key FROM m3_outbox WHERE id=?", id);
        var first = recover("outbox", id, "服务身份已修复并核对原请求", "recover");
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().path("status").asText()).isEqualTo("PENDING");
        assertThat(jdbc.queryForMap("SELECT payload,idempotency_key FROM m3_outbox WHERE id=?", id)).isEqualTo(snapshot);
        assertThat(outbox.markSent(old, TicketFixture.NOW.plusSeconds(3))).isFalse();
        outbox.markDead(old, "late", TicketFixture.NOW.plusSeconds(3));
        var replay = recover("outbox", id, "服务身份已修复并核对原请求", "recover");
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(replay.getBody().path("recoveredAt")).isEqualTo(first.getBody().path("recoveredAt"));
        assertThat(recover("outbox", id, "另一个不同恢复原因", "recover").getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_recovery_log", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE id=?", String.class, id)).isEqualTo("PENDING");
    }

    @Test void req_x_007_deadRecoveryRequiresManagementReasonAndValidWritebackCause() throws Exception {
        long ticket = report();
        long invalid = jdbc.queryForObject("INSERT INTO m3_outbox(ticket_id,action,idempotency_key,status,payload)"
                + " VALUES (?,'BLOCK_ROOM','uncausal-block','DEAD','{}') RETURNING id", Long.class, ticket);
        assertThat(recover("outbox", invalid, "已修复原因并核对请求", "cause").getStatusCode().value()).isEqualTo(409);
        assertThat(recover("outbox", invalid, "  ", "short").getStatusCode().value()).isEqualTo(400);
        manager = false;
        assertThat(recover("outbox", invalid, "已修复原因并核对请求", "denied").getStatusCode().value()).isEqualTo(403);
        manager = true;
        long release = jdbc.queryForObject("INSERT INTO m3_outbox(ticket_id,action,idempotency_key,status,payload)"
                + " VALUES (?,'RELEASE_ROOM','uncausal-release','DEAD','{}') RETURNING id", Long.class, ticket);
        assertThat(recover("outbox", release, "已修复原因并核对请求", "release").getStatusCode().value()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_recovery_log", Integer.class)).isZero();
    }

    @Test void req_x_002_acceptedTicketCannotRecoverBlockAfterReleaseConfirmed() throws Exception {
        long ticket = report();
        call("POST", "/tickets/" + ticket + ":dispatch", Map.of("assigneeId", 12), "dispatch");
        call("POST", "/tickets/" + ticket + ":start", Map.of(), "start");
        call("POST", "/tickets/" + ticket + ":complete", Map.of("repairNote", "已经更换设备并核验"), "complete");
        call("POST", "/tickets/" + ticket + ":accept", Map.of(), "accept");
        jdbc.update("UPDATE m3_outbox SET status='SENT',sent_at=? WHERE ticket_id=? AND action='RELEASE_ROOM'",
                TicketFixture.NOW.atOffset(java.time.ZoneOffset.UTC), ticket);
        jdbc.update("UPDATE m3_outbox SET status='DEAD' WHERE ticket_id=? AND action='BLOCK_ROOM'", ticket);
        long block = jdbc.queryForObject("SELECT id FROM m3_outbox WHERE ticket_id=? AND action='BLOCK_ROOM'", Long.class, ticket);
        assertThat(recover("outbox", block, "已修复原因并核对请求", "late-block").getStatusCode().value()).isEqualTo(409);
    }

    @Test void req_m3_009_deadAuditRecoversOriginalEventAndAuditsRecoveryOnce() throws Exception {
        report();
        long id = jdbc.queryForObject("SELECT id FROM m3_audit_outbox", Long.class);
        String payload = jdbc.queryForObject("SELECT payload::text FROM m3_audit_outbox WHERE id=?", String.class, id);
        jdbc.update("UPDATE m3_audit_outbox SET status='DEAD',attempts=8 WHERE id=?", id);
        assertThat(recover("audit-outbox", id, "当前服务审计权限已恢复", "audit-recover").getStatusCode().value()).isEqualTo(200);
        assertThat(recover("audit-outbox", id, "当前服务审计权限已恢复", "audit-recover").getStatusCode().value()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT payload::text FROM m3_audit_outbox WHERE id=?", String.class, id)).isEqualTo(payload);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_recovery_log", Integer.class)).isEqualTo(1);
        auditAccepted = true; runAudit(TicketFixture.NOW.plusSeconds(1));
        assertThat(jdbc.queryForObject("SELECT status FROM m3_audit_outbox WHERE id=?", String.class, id)).isEqualTo("SENT");
        assertThat(AUDITS).hasSize(2);
    }

    @Test void req_x_007_recoveredDeadHasFreshBudgetAndReleaseWaitsForOriginalBlock() throws Exception {
        long ticket = report();
        call("POST", "/tickets/" + ticket + ":dispatch", Map.of("assigneeId", 12), "dispatch");
        call("POST", "/tickets/" + ticket + ":start", Map.of(), "start");
        call("POST", "/tickets/" + ticket + ":complete", Map.of("repairNote", "更换照明设备并确认恢复"), "complete");
        call("POST", "/tickets/" + ticket + ":accept", Map.of(), "accept");
        long block = jdbc.queryForObject("SELECT id FROM m3_outbox WHERE ticket_id=? AND action='BLOCK_ROOM'", Long.class, ticket);
        jdbc.update("UPDATE m3_outbox SET status='DEAD',attempts=8 WHERE id=?", block);
        assertThat(recover("outbox", block, "服务已修复先核对原下架", "budget").getStatusCode().value()).isEqualTo(200);
        var dispatcher = context.getBean(com.fudan.csp.m3ticket.application.OutboxDispatchService.class);
        dispatcher.dispatchDue(TicketFixture.NOW.plusSeconds(1));
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE id=?", String.class, block)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT attempts-retry_base FROM m3_outbox WHERE id=?", Integer.class, block)).isEqualTo(1);
        assertThat(ROOM_REQUESTS).allMatch(request -> request.startsWith("BLOCK:"));
        roomAccepted = true;
        dispatcher.dispatchDue(TicketFixture.NOW.plusSeconds(30));
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id=? AND action='RELEASE_ROOM'", String.class, ticket))
                .isEqualTo("PENDING");
        dispatcher.dispatchDue(TicketFixture.NOW.plusSeconds(31));
        assertThat(ROOM_REQUESTS.get(ROOM_REQUESTS.size() - 1)).startsWith("RELEASE:");
        assertThat(ROOM_REQUESTS.stream().filter(request -> request.startsWith("BLOCK:")).distinct()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id=?", Boolean.class, ticket)).isFalse();
        assertThat(recover("outbox", block, "迟到重试原下架记录", "too-late").getStatusCode().value()).isEqualTo(409);
    }

    @Test void req_m3_009_recoveryAuditFailureRollsBackDeadStateReceiptAndReason() throws Exception {
        report();
        long id = jdbc.queryForObject("SELECT id FROM m3_audit_outbox", Long.class);
        jdbc.update("UPDATE m3_audit_outbox SET status='DEAD' WHERE id=?", id);
        jdbc.execute("ALTER TABLE m3_audit_outbox ADD CONSTRAINT test_no_recovery_audit CHECK (false) NOT VALID");
        try {
            assertThat(recover("audit-outbox", id, "集中身份当前授权已修复", "rollback").getStatusCode().value()).isEqualTo(500);
            assertThat(jdbc.queryForObject("SELECT status FROM m3_audit_outbox WHERE id=?", String.class, id)).isEqualTo("DEAD");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_recovery_log", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_admin_receipts", Integer.class)).isZero();
        } finally { jdbc.execute("ALTER TABLE m3_audit_outbox DROP CONSTRAINT test_no_recovery_audit"); }
    }

    private ResponseEntity<JsonNode> recover(String queue, long id, String reason, String key) throws Exception {
        return call("POST", "/" + queue + "/" + id + ":retry", Map.of("reason", reason), key);
    }

    private ResponseEntity<JsonNode> auto(long id, String key) throws Exception {
        return call("POST", "/tickets/" + id + ":auto-dispatch", Map.of(), key);
    }
    private ResponseEntity<JsonNode> coverage(long id, boolean enabled, List<String> categories, List<Integer> rooms,
            String key) throws Exception {
        return call("PUT", "/repairers/" + id, Map.of("enabled", enabled, "categories", categories, "roomIds", rooms), key);
    }
    private long report() throws Exception {
        var result = call("POST", "/tickets", Map.of("roomId", 7, "category", "LIGHTING",
                "description", "照明设备出现故障需要维修", "contactPhone", "13800000000"), "report");
        assertThat(result.getStatusCode().value()).isEqualTo(201);
        return result.getBody().path("ticketId").asLong();
    }
    private ResponseEntity<JsonNode> call(String method, String path, Object body, String key) throws Exception {
        var headers = new HttpHeaders();
        headers.setBearerAuth(IDENTITY.token("12", List.of("TICKET_MANAGE", "TICKET_DISPATCH")));
        headers.set("X-Request-Id", "10000000-0000-4000-8000-000000000001");
        if (key != null) headers.set("Idempotency-Key", "closeout-" + key);
        return http.exchange("/api/m3/v1" + path, HttpMethod.valueOf(method), new HttpEntity<>(body, headers), JsonNode.class);
    }
    private static void respond(HttpExchange exchange, int status, Object body) throws java.io.IOException {
        byte[] bytes = TicketFixture.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
