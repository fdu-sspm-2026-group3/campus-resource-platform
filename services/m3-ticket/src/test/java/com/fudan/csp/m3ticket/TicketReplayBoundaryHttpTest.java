package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

/** Real JWT/HTTP and PostgreSQL receipts; infrastructure is an HTTP fixture. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class TicketReplayBoundaryHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static final AtomicLong DENIED = new AtomicLong(-1);
    static final AtomicInteger AUTHORIZATIONS = new AtomicInteger();
    static final AtomicInteger WRITEBACKS = new AtomicInteger();
    static {
        IDENTITY.server.removeContext("/authorize");
        IDENTITY.server.createContext("/authorize", exchange -> {
            JsonNode body = TicketFixture.JSON.readTree(exchange.getRequestBody());
            AUTHORIZATIONS.incrementAndGet();
            respond(exchange, Map.of("allowed", body.path("subjectId").asLong() != DENIED.get(),
                    "reason", "CURRENT_HTTP_FIXTURE", "matchedRoles", List.of()));
        });
        IDENTITY.server.createContext("/room-blocks:block", exchange -> {
            WRITEBACKS.incrementAndGet();
            respond(exchange, Map.of("affectedSeatCount", 2, "alreadyApplied", false));
        });
        IDENTITY.server.createContext("/room-blocks:release", exchange -> {
            WRITEBACKS.incrementAndGet();
            respond(exchange, Map.of("restoredSeatCount", 2,
                    "stillBlockedSeats", List.of(), "alreadyApplied", false));
        });
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        IDENTITY.properties(registry);
        registry.add("m3.identity.service-token", () -> "synthetic-service-token");
        registry.add("m3.downstream.m1.service-token", () -> "synthetic-service-token");
        registry.add("m3.downstream.m1.base-url",
                () -> "http://localhost:" + IDENTITY.server.getAddress().getPort());
        registry.add("m3.audit.initial-delay-ms", () -> "3600000");
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
        registry.add("m3.escalation.initial-delay-ms", () -> "3600000");
    }
    @AfterAll static void stop() { IDENTITY.close(); }
    @BeforeEach void prepare() {
        DENIED.set(-1);
        AUTHORIZATIONS.set(0);
        WRITEBACKS.set(0);
        jdbc.update("DELETE FROM m3_audit_outbox");
        jdbc.update("DELETE FROM m3_admin_receipts");
        jdbc.update("DELETE FROM m3_repairers");
        TicketFixture.clear(jdbc);
    }

    @ParameterizedTest
    @ValueSource(strings = {"report", "dispatch", "reassign", "auto-dispatch", "start",
            "complete", "accept", "reject", "cancel", "rating"})
    void req_m3_009_crossSubjectSameKeyCannotReadReceipt(String action) throws Exception {
        Intent intent = intent(action);
        var first = success(intent.path(), intent.body(), intent.key());
        var before = snapshot();
        int authorizations = AUTHORIZATIONS.get();
        var rejected = request("POST", intent.path(), intent.body(), intent.key(), "13");
        assertThat(rejected.getStatusCode().value()).isEqualTo(403);
        JsonNode body = rejected.getBody();
        assertThat(body.path("code").asText()).isEqualTo(
                List.of("start", "complete").contains(action)
                        ? "NOT_ASSIGNEE" : "FORBIDDEN_MISSING_PERMISSION");
        for (String field : List.of("ticketNo", "status", "occurredAt", "createdAt", "rating",
                "alreadyProcessed")) {
            assertThat(body.has(field)).as("No protected receipt field " + field).isFalse();
        }
        assertThat(AUTHORIZATIONS.get()).isGreaterThan(authorizations);
        assertThat(snapshot()).isEqualTo(before);
        var replay = success(intent.path(), intent.body(), intent.key());
        assertThat(replay.path("alreadyProcessed").asBoolean()).isTrue();
        // Lifecycle downstream is a live projection, separate from this persisted receipt boundary.
        for (String field : List.of("ticketId", "ticketNo", "status", "occurredAt", "createdAt", "rating")) {
            assertThat(replay.get(field)).as("Original actor retains persisted " + field).isEqualTo(first.get(field));
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test void req_m3_009_revokedCurrentPermissionRejectsEvenOriginalReplay() throws Exception {
        success("/tickets", reportBody(), "revoked-report");
        var before = snapshot();
        DENIED.set(12);
        int authorizations = AUTHORIZATIONS.get();
        var rejected = request("POST", "/tickets", reportBody(), "revoked-report", "12");
        assertThat(rejected.getStatusCode().value()).isEqualTo(403);
        assertThat(rejected.getBody().path("code").asText()).isEqualTo("FORBIDDEN_MISSING_PERMISSION");
        assertThat(rejected.getBody().has("ticketNo")).isFalse();
        assertThat(AUTHORIZATIONS.get()).isEqualTo(authorizations + 1);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test void req_m3_009_crossSubjectDifferentBodyDoesNotLeakConflictReceipt() throws Exception {
        success("/tickets", reportBody(), "different-body");
        var body = new java.util.HashMap<>(reportBody());
        body.put("description", "另一主体不得通过冲突探测原回执");
        var rejected = request("POST", "/tickets", body, "different-body", "13");
        assertThat(rejected.getStatusCode().value()).isEqualTo(403);
        assertThat(rejected.getBody().path("code").asText()).isEqualTo("FORBIDDEN_MISSING_PERMISSION");
        assertThat(rejected.getBody().toString()).doesNotContain("ticketNo", "requestFingerprint");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"dispatch", "cancel", "rating"})
    void req_m3_001_reportReplayAfterLaterActionsKeepsFirstReceipt(String laterAction) throws Exception {
        var first = success("/tickets", reportBody(), "setup-report");
        long ticket = first.path("ticketId").asLong();
        Intent later = intent(laterAction);
        // intent reuses the already-created report key, then performs the requested lifecycle setup.
        assertThat(later.path()).startsWith("/tickets/" + ticket);
        success(later.path(), later.body(), later.key());
        var before = snapshot();
        String persistedBefore = jdbc.queryForObject(
                "SELECT row_to_json(t)::text FROM tickets t WHERE id=?", String.class, ticket);
        var replay = request("POST", "/tickets", reportBody(), "setup-report", "12");
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(replay.getBody().path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(withoutReplay(replay.getBody())).isEqualTo(withoutReplay(first));
        assertThat(replay.getBody().path("status").asText()).isEqualTo("REPORTED");
        assertThat(jdbc.queryForObject("SELECT row_to_json(t)::text FROM tickets t WHERE id=?",
                String.class, ticket)).isEqualTo(persistedBefore);
        assertThat(snapshot()).isEqualTo(before);
    }

    Intent intent(String action) throws Exception {
        if ("report".equals(action)) return new Intent("/tickets", reportBody(), "target");
        long ticket = report();
        String path = "/tickets/" + ticket;
        if ("auto-dispatch".equals(action)) {
            var configured = request("PUT", "/repairers/12",
                    Map.of("enabled", true, "categories", List.of("LIGHTING"), "roomIds", List.of(7)),
                    "coverage", "12");
            assertThat(configured.getStatusCode().is2xxSuccessful()).isTrue();
            return new Intent(path + ":auto-dispatch", Map.of("reassign", false), "target");
        }
        if (!List.of("dispatch", "cancel").contains(action)) {
            success(path + ":dispatch", Map.of("assigneeId", 12), "setup-dispatch");
        }
        if (List.of("complete", "accept", "reject", "rating").contains(action)) {
            success(path + ":start", Map.of(), "setup-start");
        }
        if (List.of("accept", "reject", "rating").contains(action)) {
            success(path + ":complete", Map.of("repairNote", "真实HTTP测试维修完成"), "setup-complete");
        }
        if ("rating".equals(action)) success(path + ":accept", Map.of(), "setup-accept");
        Object body = switch (action) {
            case "dispatch" -> Map.of("assigneeId", 12);
            case "reassign" -> Map.of("assigneeId", 13, "reassign", true);
            case "complete" -> Map.of("repairNote", "真实HTTP测试维修完成");
            case "reject" -> Map.of("reason", "验收未通过需要继续维修");
            case "rating" -> Map.of("score", 4, "comment", "仅本人可读的维修评价");
            default -> Map.of();
        };
        return new Intent(path + ("rating".equals(action) ? "/rating" : ":" +
                ("reassign".equals(action) ? "dispatch" : action)), body, "target");
    }
    long report() throws Exception {
        return success("/tickets", reportBody(), "setup-report").path("ticketId").asLong();
    }
    Map<String, Object> reportBody() {
        return Map.of("roomId", 7, "category", "LIGHTING",
                "description", "真实HTTP幂等主体边界测试", "contactPhone", "13800000000");
    }
    JsonNode success(String path, Object body, String key) throws Exception {
        var response = request("POST", path, body, key, "12");
        assertThat(response.getStatusCode().is2xxSuccessful())
                .as(path + " " + response.getBody()).isTrue();
        return response.getBody();
    }
    ResponseEntity<JsonNode> request(String method, String path, Object body, String key,
            String subject) throws Exception {
        var headers = new HttpHeaders();
        headers.setBearerAuth(IDENTITY.token(subject, List.of("TICKET_MANAGE", "TICKET_REPORT",
                "TICKET_READ", "TICKET_DISPATCH", "TICKET_REPAIR")));
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", "replay-boundary-" + key);
        return http.exchange("/api/m3/v1" + path, HttpMethod.valueOf(method),
                new HttpEntity<>(body, headers), JsonNode.class);
    }
    List<Integer> snapshot() {
        return List.of(count("tickets"), count("ticket_transitions"), count("ticket_ratings"),
                count("m3_outbox"), count("m3_audit_outbox"), WRITEBACKS.get());
    }
    int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
    ObjectNode withoutReplay(JsonNode body) {
        ObjectNode copy = body.deepCopy();
        copy.remove("alreadyProcessed");
        return copy;
    }
    static void respond(HttpExchange exchange, Object body) throws java.io.IOException {
        byte[] bytes = TicketFixture.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
    record Intent(String path, Object body, String key) {}
}
