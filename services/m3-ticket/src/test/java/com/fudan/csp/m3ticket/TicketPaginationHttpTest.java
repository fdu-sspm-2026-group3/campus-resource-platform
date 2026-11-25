package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

/** Real socket, RSA JWT, current authorization HTTP and committed disposable PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class TicketPaginationHttpTest {
    static final TicketFixture IDENTITY = new TicketFixture();
    static volatile boolean manager = false;
    static volatile boolean reader = true;
    static volatile int authorizationStatus = 200;
    static {
        IDENTITY.server.removeContext("/authorize");
        IDENTITY.server.createContext("/authorize", exchange -> {
            JsonNode request = TicketFixture.JSON.readTree(exchange.getRequestBody());
            boolean allowed = "TICKET_MANAGE".equals(request.path("permission").asText()) ? manager : reader;
            byte[] body = TicketFixture.JSON.writeValueAsBytes(
                    Map.of("allowed", allowed, "reason", "CURRENT", "matchedRoles", List.of()));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(authorizationStatus, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        IDENTITY.properties(registry);
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
        registry.add("m3.escalation.initial-delay-ms", () -> "3600000");
        registry.add("m3.audit.initial-delay-ms", () -> "3600000");
    }
    @AfterAll static void stop() { IDENTITY.close(); }
    @BeforeEach void prepare() {
        TicketFixture.clear(jdbc);
        manager = false; reader = true; authorizationStatus = 200;
    }

    @ParameterizedTest
    @CsvSource({"page,-1", "page,-2147483648", "size,0", "size,-1", "size,101", "size,2147483647"})
    void req_m3_010_outsideContractPagingIs400WithoutChangingData(String parameter, String value) throws Exception {
        seed(12, null);
        String trace = UUID.randomUUID().toString();
        var response = call("?" + parameter + "=" + value, IDENTITY.token("12"), trace);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody().path("code").asText()).isEqualTo("INVALID_ARGUMENT");
        assertThat(response.getBody().path("message").asText()).isNotBlank();
        assertThat(response.getBody().path("traceId").asText()).isEqualTo(trace);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions", Integer.class)).isZero();
    }

    @ParameterizedTest
    @CsvSource({"page,2147483648", "page,abc", "size,1.5"})
    void req_m3_010_nonIntegerPagingRemains400(String parameter, String value) throws Exception {
        var response = call("?" + parameter + "=" + value, IDENTITY.token("12"), UUID.randomUUID().toString());
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody().path("code").asText()).isEqualTo("INVALID_ARGUMENT");
    }

    @Test void req_m3_010_defaultsBoundariesAndPageOrderPreserveVisibility() throws Exception {
        long first = seed(12, null);
        long second = seed(12, null);
        long assigned = seed(13, 3041L);
        seed(13, null);
        String reporter = IDENTITY.token("12");
        var defaults = ok(call("", reporter, null));
        assertThat(defaults.path("page").asInt()).isZero();
        assertThat(defaults.path("size").asInt()).isEqualTo(20);
        assertThat(defaults.path("total").asLong()).isEqualTo(2);
        assertThat(defaults.path("items")).hasSize(2);
        assertThat(defaults.path("items").get(0).path("ticketId").asLong()).isEqualTo(second);
        assertThat(ok(call("?page=0&size=1", reporter, null)).path("items").get(0).path("ticketId").asLong())
                .isEqualTo(second);
        assertThat(ok(call("?page=1&size=1", reporter, null)).path("items").get(0).path("ticketId").asLong())
                .isEqualTo(first);
        var empty = ok(call("?page=2&size=1", reporter, null));
        assertThat(empty.path("items")).isEmpty();
        assertThat(empty.path("total").asLong()).isEqualTo(2);
        assertThat(ok(call("?size=100", reporter, null)).path("size").asInt()).isEqualTo(100);
        var repairer = ok(call("?page=0&size=100", IDENTITY.token("3041"), null));
        assertThat(repairer.path("total").asLong()).isEqualTo(1);
        assertThat(repairer.path("items").get(0).path("ticketId").asLong()).isEqualTo(assigned);
        assertThat(ok(call("?assigneeId=3041&reporterId=13", reporter, null)).path("total").asLong())
                .isEqualTo(2);
    }

    @Test void req_m3_010_largeValidPageNeverOverflowsOffsetOrReturnsOtherRows() throws Exception {
        seed(12, null);
        var page = ok(call("?page=2147483647&size=100", IDENTITY.token("12"), null));
        assertThat(page.path("page").asInt()).isEqualTo(Integer.MAX_VALUE);
        assertThat(page.path("size").asInt()).isEqualTo(100);
        assertThat(page.path("total").asLong()).isEqualTo(1);
        assertThat(page.path("items")).isEmpty();
    }

    @Test void req_m3_010_currentGrantAndRevocationStillControlAdminVisibility() throws Exception {
        seed(12, null); seed(13, null);
        String token = IDENTITY.token("12");
        manager = true;
        assertThat(ok(call("?size=1", token, null)).path("total").asLong()).isEqualTo(2);
        manager = false;
        String staleManager = IDENTITY.token("12", List.of("TICKET_MANAGE", "TICKET_READ"));
        assertThat(ok(call("?size=1", staleManager, null)).path("total").asLong()).isEqualTo(1);
        reader = false;
        var denied = call("?page=-1", staleManager, null);
        assertThat(denied.getStatusCode().value()).isEqualTo(403);
        assertThat(denied.getBody().path("code").asText()).isEqualTo("FORBIDDEN_MISSING_PERMISSION");
        authorizationStatus = 503;
        var unavailable = call("?size=101", staleManager, null);
        assertThat(unavailable.getStatusCode().value()).isEqualTo(503);
        assertThat(unavailable.getBody().path("code").asText()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(call("?page=-1", null, null).getStatusCode().value()).isEqualTo(401);
    }

    private ResponseEntity<JsonNode> call(String query, String token, String trace) {
        var headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        if (trace != null) headers.set("X-Request-Id", trace);
        return http.exchange("/api/m3/v1/tickets" + query, HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class);
    }

    private JsonNode ok(ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    private long seed(long reporter, Long assignee) {
        String number = "T20261106" + String.format("%03d",
                700 + jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class));
        return jdbc.queryForObject("INSERT INTO tickets(ticket_no,status,room_id,category,description,"
                        + "contact_phone,reporter_id,assignee_id,created_at,updated_at) VALUES "
                        + "(?,'REPORTED',7,'LIGHTING','分页测试照明故障','00000000000',?,?,?,?) RETURNING id",
                Long.class, number, reporter, assignee,
                TicketFixture.NOW.atOffset(java.time.ZoneOffset.UTC),
                TicketFixture.NOW.atOffset(java.time.ZoneOffset.UTC));
    }
}
