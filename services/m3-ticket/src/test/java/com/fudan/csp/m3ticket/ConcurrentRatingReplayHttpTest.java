package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class ConcurrentRatingReplayHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static {
        IDENTITY.server.createContext("/room-blocks:block", exchange ->
                respond(exchange, Map.of("affectedSeatCount", 2, "alreadyApplied", false)));
        IDENTITY.server.createContext("/room-blocks:release", exchange ->
                respond(exchange, Map.of("restoredSeatCount", 2,
                        "stillBlockedSeats", List.of(), "alreadyApplied", false)));
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        IDENTITY.properties(registry);
        registry.add("m3.downstream.m1.service-token", () -> "synthetic-service-token");
        registry.add("m3.downstream.m1.base-url",
                () -> "http://localhost:" + IDENTITY.server.getAddress().getPort());
        registry.add("m3.audit.initial-delay-ms", () -> "3600000");
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
        registry.add("m3.escalation.initial-delay-ms", () -> "3600000");
    }
    @AfterAll static void stop() { IDENTITY.close(); }
    @BeforeEach void clear() {
        jdbc.update("DELETE FROM m3_audit_outbox");
        jdbc.update("DELETE FROM m3_admin_receipts");
        TicketFixture.clear(jdbc);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void req_m3_006_rowLockRechecksSameKeyButDifferentKeyRemainsConflict(boolean sameKey) throws Exception {
        long ticket = acceptedTicket();
        String path = "/tickets/" + ticket + "/rating";
        Map<String, Object> body = Map.of("score", 5, "comment", "确定真实行锁屏障并发评价");
        int notificationsBefore = count("m3_outbox");
        int auditsBefore = count("m3_audit_outbox");
        var pool = Executors.newFixedThreadPool(2);
        List<ResponseEntity<JsonNode>> responses;
        try (Connection lock = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())) {
            lock.setAutoCommit(false);
            try (var statement = lock.prepareStatement("SELECT id FROM tickets WHERE id=? FOR UPDATE")) {
                statement.setLong(1, ticket);
                statement.executeQuery().close();
            }
            var first = pool.submit(() -> request(path, body, "rating-first"));
            var second = pool.submit(() -> request(path, body, sameKey ? "rating-first" : "rating-second"));
            long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            long waiting = 0;
            while (waiting < 2 && System.nanoTime() < deadline) {
                waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()"
                        + " AND wait_event_type='Lock' AND query LIKE '%FROM tickets%' AND query LIKE '%FOR UPDATE%'",
                        Long.class);
                if (waiting < 2) Thread.sleep(20);
            }
            assertThat(waiting).as("Both HTTP requests read no receipt and wait on the real ticket row").isEqualTo(2);
            lock.commit();
            responses = List.of(first.get(8, TimeUnit.SECONDS), second.get(8, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        List<Integer> statuses = responses.stream().map(response -> response.getStatusCode().value()).toList();
        if (sameKey) {
            assertThat(statuses).containsExactly(201, 201);
            JsonNode a = responses.get(0).getBody(), b = responses.get(1).getBody();
            assertThat(a.path("ticketId").asLong()).isEqualTo(ticket);
            assertThat(b.path("ticketId")).isEqualTo(a.path("ticketId"));
            assertThat(a.path("rating")).isEqualTo(b.path("rating"));
            assertThat(a.path("rating").path("score").asInt()).isEqualTo(5);
            assertThat(a.path("rating").path("comment").asText()).isEqualTo(body.get("comment"));
            assertThat(List.of(a.path("alreadyProcessed").asBoolean(), b.path("alreadyProcessed").asBoolean()))
                    .containsExactlyInAnyOrder(false, true);
        } else {
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
            JsonNode conflict = responses.stream().filter(response -> response.getStatusCode().value() == 409)
                    .findFirst().orElseThrow().getBody();
            assertThat(conflict.path("code").asText()).isEqualTo("TICKET_ALREADY_RATED");
        }
        assertThat(count("ticket_ratings")).isEqualTo(1);
        assertThat(count("m3_outbox")).isEqualTo(notificationsBefore + 1);
        assertThat(count("m3_audit_outbox")).isEqualTo(auditsBefore + 1);
        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id=?", String.class, ticket))
                .isEqualTo("ACCEPTED");
    }

    private long acceptedTicket() throws Exception {
        var report = request("/tickets", Map.of("roomId", 7, "category", "LIGHTING",
                "description", "并发评价准备真实业务工单", "contactPhone", "13800000000"), "report");
        assertThat(report.getStatusCode().value()).isEqualTo(201);
        long ticket = report.getBody().path("ticketId").asLong();
        String path = "/tickets/" + ticket;
        for (String action : List.of("dispatch", "start", "complete", "accept")) {
            Object body = switch (action) {
                case "dispatch" -> Map.of("assigneeId", 12);
                case "complete" -> Map.of("repairNote", "真实业务维修完成说明");
                default -> Map.of();
            };
            var response = request(path + ":" + action, body, action);
            assertThat(response.getStatusCode().value()).as(action + " " + response.getBody()).isEqualTo(200);
        }
        return ticket;
    }
    private ResponseEntity<JsonNode> request(String path, Object body, String key) throws Exception {
        var headers = new HttpHeaders();
        headers.setBearerAuth(IDENTITY.token("12", List.of("TICKET_REPORT", "TICKET_DISPATCH", "TICKET_REPAIR")));
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", "concurrent-rating-" + key);
        return http.exchange("/api/m3/v1" + path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
    private static void respond(HttpExchange exchange, Object body) throws java.io.IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] bytes = TicketFixture.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
}
