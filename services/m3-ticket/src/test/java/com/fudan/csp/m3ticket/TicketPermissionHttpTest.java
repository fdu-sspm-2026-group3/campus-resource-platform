package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers
@Import(TicketFixture.FixedTime.class)
class TicketPermissionHttpTest {
    static final TicketFixture HTTP = new TicketFixture();
    static volatile Set<String> allowed = Set.of();
    static volatile int authStatus = 200;
    static final HttpServer IDENTITY = identity();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        HTTP.properties(p);
        p.add("m3.identity.base-url", () -> "http://localhost:" + IDENTITY.getAddress().getPort());
    }
    @AfterAll static void close() { HTTP.close(); IDENTITY.stop(0); }
    @BeforeEach void reset() { TicketFixture.clear(jdbc); allowed = Set.of(); authStatus = 200; }

    @Test void req_m3_001_currentDenialOverridesSignedReportClaim() throws Exception {
        mvc.perform(post("/api/m3/v1/tickets")
                .header("Authorization", "Bearer " + HTTP.token("12"))
                .header("Idempotency-Key", "permission-report")
                .contentType(MediaType.APPLICATION_JSON)
                .content(TicketFixture.JSON.writeValueAsString(Map.of("roomId", 7, "category", "LIGHTING",
                        "description", "测试教室照明设备损坏", "contactPhone", "00000000000"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isZero();
    }

    @Test void req_m3_002_dispatchCannotBypassMissingCurrentPermission() throws Exception {
        mvc.perform(post("/api/m3/v1/tickets/999:dispatch")
                .header("Authorization", "Bearer " + HTTP.token("12", List.of("TICKET_DISPATCH")))
                .header("Idempotency-Key", "permission-dispatch").contentType(MediaType.APPLICATION_JSON)
                .content("{\"assigneeId\":3041}"))
                .andExpect(status().isForbidden());
    }

    @Test void req_m3_010_liveManagerGrantWorksWithoutStaleTokenClaim() throws Exception {
        allowed = Set.of("TICKET_MANAGE");
        mvc.perform(get("/api/m3/v1/outbox").header("Authorization", "Bearer " + HTTP.token("12")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        allowed = Set.of();
        mvc.perform(get("/api/m3/v1/outbox")
                .header("Authorization", "Bearer " + HTTP.token("12", List.of("TICKET_MANAGE"))))
                .andExpect(status().isForbidden());
    }

    @Test void req_m3_010_permissionOutageFailsClosedWithTrace() throws Exception {
        authStatus = 503;
        mvc.perform(get("/api/m3/v1/tickets").header("Authorization", "Bearer " + HTTP.token("12"))
                .header("X-Request-Id", "11111111-1111-4111-8111-111111111111"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"))
                .andExpect(jsonPath("$.traceId").value("11111111-1111-4111-8111-111111111111"));
    }

    private static HttpServer identity() {
        try {
            var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/authorize", e -> {
                var body = TicketFixture.JSON.readTree(e.getRequestBody());
                byte[] bytes = TicketFixture.JSON.writeValueAsBytes(Map.of("allowed",
                        allowed.contains(body.path("permission").asText()), "reason", "CURRENT",
                        "matchedRoles", List.of()));
                e.getResponseHeaders().set("Content-Type", "application/json");
                e.sendResponseHeaders(authStatus, bytes.length);
                try (var output = e.getResponseBody()) { output.write(bytes); }
            });
            server.start(); return server;
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
