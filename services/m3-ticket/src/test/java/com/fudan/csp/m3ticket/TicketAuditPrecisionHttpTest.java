package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m3ticket.application.EscalationService;
import com.fudan.csp.m3ticket.application.TicketAuditDispatcher;
import com.sun.net.httpserver.HttpExchange;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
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
import org.springframework.context.annotation.Primary;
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

/** Nanosecond Clock, real PostgreSQL and socket HTTP; no precision tolerance. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TicketAuditPrecisionHttpTest.TimeConfiguration.class)
class TicketAuditPrecisionHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static final AtomicReference<Instant> NOW = new AtomicReference<>();
    static final List<JsonNode> AUDITS = new CopyOnWriteArrayList<>();
    static {
        IDENTITY.server.createContext("/audit-events", exchange -> {
            JsonNode body = TicketFixture.JSON.readTree(exchange.getRequestBody());
            AUDITS.add(body);
            boolean valid = body.has("actorId") && ("SYSTEM".equals(body.path("actorType").asText())
                    ? body.path("actorId").isNull() : body.path("actorId").isIntegralNumber());
            respond(exchange, valid ? 202 : 400, Map.of("code", "INVALID_ARGUMENT"));
        });
        IDENTITY.server.createContext("/room-blocks:block", exchange ->
                respond(exchange, 200, Map.of("affectedSeatCount", 2, "alreadyProcessed", false)));
        IDENTITY.server.createContext("/room-blocks:release", exchange ->
                respond(exchange, 200, Map.of("restoredSeatCount", 2,
                        "stillBlockedSeats", List.of(), "alreadyProcessed", false)));
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired TicketAuditDispatcher dispatcher;
    @Autowired EscalationService escalation;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        IDENTITY.properties(registry);
        registry.add("m3.identity.service-token", () -> "synthetic-service-token");
        registry.add("m3.downstream.m1.service-token", () -> "synthetic-service-token");
        registry.add("m3.downstream.m1.base-url",
                () -> "http://localhost:" + IDENTITY.server.getAddress().getPort());
        registry.add("m3.audit.initial-delay-ms", () -> "3600000");
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
        registry.add("m3.escalation.initial-delay-ms", () -> "3600000");
        registry.add("m3.escalation.dispatch-timeout", () -> "1m");
    }
    @AfterAll static void stop() { IDENTITY.close(); }
    @BeforeEach void prepare() {
        jdbc.update("DELETE FROM m3_audit_outbox");
        TicketFixture.clear(jdbc);
        AUDITS.clear();
        NOW.set(TicketFixture.NOW.plusNanos(123456789));
    }

    @Test void req_m3_009_transitionAuditUsesExactlyPersistedTimelineInstant() throws Exception {
        long ticket = report();
        Instant persisted = jdbc.queryForObject(
                "SELECT occurred_at FROM ticket_transitions WHERE ticket_id=? AND action='REPORT'",
                OffsetDateTime.class, ticket).toInstant();
        assertThat(persisted).isNotEqualTo(NOW.get());
        dispatcher.dispatchDue(NOW.get().plusSeconds(1));
        assertThat(AUDITS).hasSize(1);
        JsonNode event = AUDITS.get(0);
        JsonNode row = call("GET", "/tickets/" + ticket + "/timeline", null, null)
                .getBody().path("records").get(0);
        assertThat(Instant.parse(event.path("occurredAt").asText())).isEqualTo(persisted);
        assertThat(OffsetDateTime.parse(row.path("occurredAt").asText()).toInstant()).isEqualTo(persisted);
        assertThat(event.path("action").asText()).isEqualTo("TICKET_REPORT");
        assertThat(event.path("actorId").asLong()).isEqualTo(12);
    }

    @Test void req_m3_009_ratingAuditUsesExactlyPersistedRatingInstant() throws Exception {
        long ticket = report();
        call("POST", "/tickets/" + ticket + ":dispatch", Map.of("assigneeId", 12), "dispatch");
        call("POST", "/tickets/" + ticket + ":start", Map.of(), "start");
        call("POST", "/tickets/" + ticket + ":complete", Map.of("repairNote", "测试维修已完成"), "complete");
        call("POST", "/tickets/" + ticket + ":accept", Map.of(), "accept");
        Map<String, Object> body = Map.of("score", 5, "comment", "精确持久时间测试评价");
        assertThat(call("POST", "/tickets/" + ticket + "/rating", body, "rating")
                .getStatusCode().value()).isEqualTo(201);
        Instant persisted = jdbc.queryForObject("SELECT created_at FROM ticket_ratings WHERE ticket_id=?",
                OffsetDateTime.class, ticket).toInstant();
        assertThat(persisted).isNotEqualTo(NOW.get());
        JsonNode replay = call("POST", "/tickets/" + ticket + "/rating", body, "rating").getBody();
        assertThat(OffsetDateTime.parse(replay.path("rating").path("createdAt").asText()).toInstant())
                .isEqualTo(persisted);
        dispatcher.dispatchDue(NOW.get().plusSeconds(1));
        JsonNode event = AUDITS.stream().filter(e -> "TICKET_RATED".equals(e.path("action").asText()))
                .findFirst().orElseThrow();
        assertThat(Instant.parse(event.path("occurredAt").asText())).isEqualTo(persisted);
        assertThat(event.path("after").path("score").asInt()).isEqualTo(5);
    }

    @Test void req_m3_009_systemAuditKeepsRequiredExplicitNullThroughHttp() throws Exception {
        long ticket = report();
        call("POST", "/tickets/" + ticket + ":dispatch", Map.of("assigneeId", 12), "dispatch");
        NOW.set(NOW.get().plusSeconds(61));
        assertThat(escalation.escalateDue(NOW.get())).isEqualTo(1);
        dispatcher.dispatchDue(NOW.get().plusSeconds(1));
        JsonNode event = AUDITS.stream().filter(e -> "TICKET_ESCALATE".equals(e.path("action").asText()))
                .findFirst().orElseThrow();
        assertThat(event.has("actorId")).as("SYSTEM still requires actorId:null").isTrue();
        assertThat(event.path("actorId").isNull()).isTrue();
        assertThat(event.path("actorType").asText()).isEqualTo("SYSTEM");
        Instant persisted = jdbc.queryForObject(
                "SELECT occurred_at FROM ticket_transitions WHERE ticket_id=? AND action='ESCALATE'",
                OffsetDateTime.class, ticket).toInstant();
        assertThat(Instant.parse(event.path("occurredAt").asText())).isEqualTo(persisted);
        assertThat(jdbc.queryForObject("SELECT status FROM m3_audit_outbox WHERE event_id=?",
                String.class, event.path("eventId").asText())).isEqualTo("SENT");
    }

    private long report() throws Exception {
        var response = call("POST", "/tickets", Map.of("roomId", 7, "category", "LIGHTING",
                "description", "纳秒时钟真实审计验证", "contactPhone", "13800000000"), "report");
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return response.getBody().path("ticketId").asLong();
    }
    private ResponseEntity<JsonNode> call(String method, String path, Object body, String key) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(IDENTITY.token("12", List.of("TICKET_MANAGE", "TICKET_REPORT",
                "TICKET_READ", "TICKET_DISPATCH", "TICKET_REPAIR")));
        headers.set("Content-Type", "application/json");
        if (key != null) headers.set("Idempotency-Key", "audit-precision-" + key);
        var response = http.exchange("/api/m3/v1" + path, HttpMethod.valueOf(method),
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful())
                .as(method + path + " status=" + response.getStatusCode() + " body=" + response.getBody()).isTrue();
        return response;
    }
    private static void respond(HttpExchange exchange, int status, Object body) throws java.io.IOException {
        byte[] bytes = TicketFixture.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
    @TestConfiguration static class TimeConfiguration {
        @Bean @Primary Clock auditNanosecondClock() {
            return new Clock() {
                public ZoneId getZone() { return ZoneId.of("Asia/Shanghai"); }
                public Clock withZone(ZoneId zone) { return this; }
                public Instant instant() { return NOW.get(); }
            };
        }
    }
}
