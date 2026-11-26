package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** First receipts and replay use the exact PostgreSQL instant, without a tolerance. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TicketReceiptPrecisionHttpTest.TimeConfiguration.class)
class TicketReceiptPrecisionHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static final AtomicReference<Instant> NOW = new AtomicReference<>();
    static {
        IDENTITY.server.removeContext("/authorize");
        IDENTITY.server.createContext("/authorize", exchange -> respond(exchange,
                Map.of("allowed", true, "reason", "HTTP_FIXTURE", "matchedRoles", List.of())));
        IDENTITY.server.createContext("/room-blocks:block", exchange ->
                respond(exchange, Map.of("affectedSeatCount", 2, "alreadyProcessed", false)));
        IDENTITY.server.createContext("/room-blocks:release", exchange ->
                respond(exchange, Map.of("restoredSeatCount", 2,
                        "stillBlockedSeats", List.of(), "alreadyProcessed", false)));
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
        jdbc.update("DELETE FROM m3_audit_outbox");
        jdbc.update("DELETE FROM m3_admin_receipts");
        jdbc.update("DELETE FROM m3_repairers");
        TicketFixture.clear(jdbc);
        NOW.set(TicketFixture.NOW.plusNanos(123456789));
    }

    @Test void req_m3_001_firstReportTimeIsExactlyPersistedAndReplayed() throws Exception {
        JsonNode first = request("POST", "/tickets", reportBody(), "report");
        long ticket = first.path("ticketId").asLong();
        Instant persisted = jdbc.queryForObject("SELECT created_at FROM tickets WHERE id=?",
                OffsetDateTime.class, ticket).toInstant();
        assertThat(persisted).isNotEqualTo(NOW.get());
        NOW.set(NOW.get().plusSeconds(2));
        JsonNode replay = request("POST", "/tickets", reportBody(), "report");
        assertExact(first.path("createdAt"), replay.path("createdAt"), persisted);
        assertThat(replay.path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions", Integer.class)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"dispatch", "reassign", "auto-dispatch"})
    void req_m3_002_firstDispatchTimeIsExactlyPersistedAndReplayed(String action) throws Exception {
        long ticket = report();
        if ("reassign".equals(action)) dispatch(ticket);
        if ("auto-dispatch".equals(action)) {
            request("PUT", "/repairers/12", Map.of("enabled", true, "categories", List.of("LIGHTING"),
                    "roomIds", List.of(7)), "coverage");
        }
        NOW.set(TicketFixture.NOW.plusSeconds(1).plusNanos(999999789));
        String path = "/tickets/" + ticket + ":" + ("auto-dispatch".equals(action) ? action : "dispatch");
        Map<String, Object> body = "auto-dispatch".equals(action)
                ? Map.of("note", "唯一真实候选", "reassign", false)
                : Map.of("assigneeId", 12, "reassign", "reassign".equals(action), "note", "精确派单回执");
        JsonNode first = request("POST", path, body, "target");
        Instant persisted = transitionInstant();
        int count = transitions(ticket);
        NOW.set(NOW.get().plusSeconds(2));
        JsonNode replay = request("POST", path, body, "target");
        assertExact(first.path("occurredAt"), replay.path("occurredAt"), persisted);
        assertThat(replay.path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(replay.path("status")).isEqualTo(first.path("status"));
        assertThat(transitions(ticket)).isEqualTo(count);
    }

    @ParameterizedTest
    @ValueSource(strings = {"start", "complete", "reject", "accept", "cancel"})
    void req_m3_009_firstLifecycleTimeIsExactlyPersistedAndReplayed(String action) throws Exception {
        long ticket = report();
        dispatch(ticket);
        if (!List.of("start", "cancel").contains(action)) {
            request("POST", "/tickets/" + ticket + ":start", Map.of(), "setup-start");
        }
        if (List.of("reject", "accept").contains(action)) {
            request("POST", "/tickets/" + ticket + ":complete",
                    Map.of("repairNote", "真实测试维修完成"), "setup-complete");
        }
        NOW.set(TicketFixture.NOW.plusSeconds(1).plusNanos(123456789));
        Map<String, Object> body = switch (action) {
            case "complete" -> Map.of("repairNote", "精确首次完工回执");
            case "reject" -> Map.of("reason", "真实返修需要继续维修");
            default -> Map.of();
        };
        String path = "/tickets/" + ticket + ":" + action;
        JsonNode first = request("POST", path, body, "target");
        Instant persisted = transitionInstant();
        int count = transitions(ticket);
        int writebacks = jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=?",
                Integer.class, ticket);
        NOW.set(NOW.get().plusSeconds(2));
        JsonNode replay = request("POST", path, body, "target");
        assertExact(first.path("occurredAt"), replay.path("occurredAt"), persisted);
        assertThat(replay.path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(replay.path("status")).isEqualTo(first.path("status"));
        assertThat(transitions(ticket)).isEqualTo(count);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=?",
                Integer.class, ticket)).isEqualTo(writebacks);
    }

    @Test void req_m3_006_firstRatingTimeIsExactlyPersistedAndReplayed() throws Exception {
        long ticket = report();
        dispatch(ticket);
        request("POST", "/tickets/" + ticket + ":start", Map.of(), "setup-start");
        request("POST", "/tickets/" + ticket + ":complete",
                Map.of("repairNote", "真实测试维修完成"), "setup-complete");
        request("POST", "/tickets/" + ticket + ":accept", Map.of(), "setup-accept");
        NOW.set(TicketFixture.NOW.plusSeconds(1).plusNanos(999999789));
        String path = "/tickets/" + ticket + "/rating";
        Map<String, Object> body = Map.of("score", 5, "comment", "首次回执精确时间");
        JsonNode first = request("POST", path, body, "rating");
        Instant persisted = jdbc.queryForObject("SELECT created_at FROM ticket_ratings WHERE ticket_id=?",
                OffsetDateTime.class, ticket).toInstant();
        NOW.set(NOW.get().plusSeconds(2));
        JsonNode replay = request("POST", path, body, "rating");
        assertExact(first.path("rating").path("createdAt"), replay.path("rating").path("createdAt"), persisted);
        assertThat(replay.path("alreadyProcessed").asBoolean()).isTrue();
        assertThat(replay.path("rating")).isEqualTo(first.path("rating"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_ratings WHERE ticket_id=?",
                Integer.class, ticket)).isEqualTo(1);
    }

    private void assertExact(JsonNode first, JsonNode replay, Instant persisted) {
        assertThat(first).isEqualTo(replay);
        assertThat(OffsetDateTime.parse(first.asText()).toInstant()).isEqualTo(persisted);
    }
    private Instant transitionInstant() {
        return jdbc.queryForObject("SELECT occurred_at FROM ticket_transitions WHERE idempotency_key=?",
                OffsetDateTime.class, "receipt-precision-target").toInstant();
    }
    private int transitions(long ticket) {
        return jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id=?",
                Integer.class, ticket);
    }
    private long report() throws Exception {
        return request("POST", "/tickets", reportBody(), "report").path("ticketId").asLong();
    }
    private void dispatch(long ticket) throws Exception {
        request("POST", "/tickets/" + ticket + ":dispatch", Map.of("assigneeId", 12), "setup-dispatch");
    }
    private Map<String, Object> reportBody() {
        return Map.of("roomId", 7, "category", "LIGHTING",
                "description", "纳秒首次回执真实PG验证", "contactPhone", "13800000000");
    }
    private JsonNode request(String method, String path, Object body, String key) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(IDENTITY.token("12", List.of("TICKET_MANAGE", "TICKET_REPORT",
                "TICKET_READ", "TICKET_DISPATCH", "TICKET_REPAIR")));
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", "receipt-precision-" + key);
        var response = http.exchange("/api/m3/v1" + path, HttpMethod.valueOf(method),
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful())
                .as(method + path + " status=" + response.getStatusCode() + " body=" + response.getBody()).isTrue();
        return response.getBody();
    }
    private static void respond(HttpExchange exchange, Object body) throws java.io.IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] bytes = TicketFixture.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
    @TestConfiguration static class TimeConfiguration {
        @Bean @Primary Clock receiptNanosecondClock() {
            return new Clock() {
                public ZoneId getZone() { return ZoneId.of("Asia/Shanghai"); }
                public Clock withZone(ZoneId zone) { return this; }
                public Instant instant() { return NOW.get(); }
            };
        }
    }
}
