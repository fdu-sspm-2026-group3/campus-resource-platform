package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fudan.csp.m3ticket.application.OutboxDispatchService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real M3 HTTP/PG and actual HTTP response faults; no replacement of the writeback client. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class ResponseLossHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static final List<String> BODIES = new CopyOnWriteArrayList<>();
    static final List<String> KEYS = new CopyOnWriteArrayList<>();
    static volatile String response = "DROP";
    static final HttpServer m1Server = server();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired OutboxDispatchService outbox;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        IDENTITY.properties(registry);
        registry.add("m3.downstream.m1.base-url", () -> "http://localhost:" + m1Server.getAddress().getPort());
        registry.add("m3.downstream.m1.service-token", () -> "synthetic-service-token");
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
    }
    @AfterAll static void stop() { m1Server.stop(0); IDENTITY.close(); }
    @BeforeEach void prepare() { TicketFixture.clear(jdbc); BODIES.clear(); KEYS.clear(); response = "DROP"; }

    @Test void req_x_007_responseClosedAfterRequestKeepsStartPendingAndRetriesOriginalPayload() throws Exception {
        long id = seed("DISPATCHED", false);
        operate(id, "start", "3041");
        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id=?", String.class, id)).isEqualTo("IN_REPAIR");
        confirmPendingAndRecover(id, "BLOCK_ROOM");
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id=?", Boolean.class, id)).isTrue();
    }

    @Test void req_x_007_unreadableReleaseResponseKeepsAcceptancePendingAndRetriesOriginalPayload() throws Exception {
        long id = seed("COMPLETED", true);
        response = "INVALID_JSON";
        operate(id, "accept", "12");
        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id=?", String.class, id)).isEqualTo("ACCEPTED");
        confirmPendingAndRecover(id, "RELEASE_ROOM");
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id=?", Boolean.class, id)).isFalse();
    }

    private void operate(long id, String action, String actor) throws Exception {
        mvc.perform(post("/api/m3/v1/tickets/{id}:" + action, id)
                .header("Authorization", "Bearer " + IDENTITY.token(actor))
                .header("Idempotency-Key", "response-loss-" + action)
                .contentType("application/json").content("{}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("DOWNSTREAM_SYNC_PENDING"));
    }

    private void confirmPendingAndRecover(long id, String action) {
        assertThat(BODIES).hasSize(3);
        assertThat(BODIES.stream().distinct()).hasSize(1);
        assertThat(KEYS.stream().distinct()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id=? AND action=?",
                String.class, id, action)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT attempts FROM m3_outbox WHERE ticket_id=? AND action=?",
                Integer.class, id, action)).isZero();
        response = "VALID";
        outbox.dispatchDue(TicketFixture.NOW.plusSeconds(1));
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id=? AND action=?",
                String.class, id, action)).isEqualTo("SENT");
        assertThat(BODIES).hasSize(4);
        assertThat(BODIES.stream().distinct()).hasSize(1);
        assertThat(KEYS.stream().distinct()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id=?",
                Integer.class, id)).isEqualTo(1);
    }

    private long seed(String state, boolean active) {
        return jdbc.queryForObject("INSERT INTO tickets(ticket_no,status,room_id,category,description,"
                + "contact_phone,reporter_id,assignee_id,repair_note,room_block_active,dispatched_at,started_at,completed_at)"
                + " VALUES ('T20261106901',?,7,'LIGHTING','故障响应读取测试','00000000000',12,3041,'照明故障已修复',?,"
                + "'2026-11-06T01:00:00Z','2026-11-06T01:00:00Z','2026-11-06T01:30:00Z') RETURNING id",
                Long.class, state, active);
    }

    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    KEYS.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                    if ("DROP".equals(response)) return;
                    byte[] body = ("INVALID_JSON".equals(response) ? "{broken"
                            : "{\"affectedSeatCount\":48,\"restoredSeatCount\":48,\"stillBlockedSeats\":[],\"alreadyApplied\":false}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            return server;
        } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
    }
}
