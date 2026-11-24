package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.AuditDelivery;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** A stopped database must never be acknowledged as durable acceptance. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "d-identity.audit.scheduler-enabled=false",
        "spring.datasource.hikari.connection-timeout=250",
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.data-source-properties.socketTimeout=1",
        "spring.datasource.hikari.data-source-properties.connectTimeout=1"
})
@Testcontainers
class AuditDatabaseRecoveryHttpTest {
    private static final String BASE = "/api/d/identity/v1";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withUrlParam("socketTimeout", "1").withUrlParam("connectTimeout", "1");
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuditDelivery delivery;
    @Autowired Clock clock;

    @Test
    void req_d_004_databaseOutageReturns503AndSameIntentRecoversWithoutDuplicates() {
        String admin = login("demo.admin", "Admin#2026");
        String password = UUID.randomUUID().toString();
        ResponseEntity<JsonNode> issued = call("/admin/service-accounts", Map.of(
                "username", "outage.m2", "password", password, "service", "m2-room",
                "permissions", List.of("AUDIT_SUBMIT")), admin, UUID.randomUUID().toString());
        assertThat(issued.getStatusCode().value()).isEqualTo(201);
        String service = login("outage.m2", password);
        JsonNode warmup = event("healthy-event");
        assertThat(submit(warmup, service, "healthy-key").getStatusCode().value()).isEqualTo(202);
        JsonNode retryEvent = event("database-outage-event");
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(PG.getContainerId()).exec();
        try {
            ResponseEntity<JsonNode> rejected = submit(retryEvent, service, "outage-key");
            assertThat(rejected.getStatusCode().value()).isEqualTo(503);
            assertThat(rejected.getBody().path("code").asText()).isEqualTo("UPSTREAM_UNAVAILABLE");
            assertThat(rejected.getBody().path("traceId").asText()).isNotBlank();
            assertThat(rejected.getBody().toString()).doesNotContain("jdbc:", "password", "PSQLException");
        } finally {
            docker.unpauseContainerCmd(PG.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(15)).ignoreExceptions().untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_inbox WHERE event_id=?",
                Long.class, "database-outage-event")).isZero();
        assertThat(submit(retryEvent, service, "outage-key").getStatusCode().value()).isEqualTo(202);
        assertThat(submit(retryEvent, service, "outage-key").getStatusCode().value()).isEqualTo(202);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_inbox WHERE event_id=?",
                Long.class, "database-outage-event")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_request_receipt WHERE idempotency_key=?",
                Long.class, "outage-key")).isEqualTo(1);
        delivery.drain();
        delivery.drain();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event WHERE event_id=?",
                Long.class, "database-outage-event")).isEqualTo(1);
    }

    private JsonNode event(String id) {
        return json.createObjectNode().put("eventId", id).put("service", "m2-room")
                .putNull("actorId").put("actorType", "SYSTEM").put("action", "RECOVERY_TEST")
                .put("resourceType", "room").put("resourceId", "2")
                .put("occurredAt", clock.instant().toString()).put("requestId", UUID.randomUUID().toString());
    }

    private String login(String username, String password) {
        ResponseEntity<JsonNode> response = call("/auth/login", Map.of(
                "username", username, "password", password, "channel", "WEB"), null, UUID.randomUUID().toString());
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody().path("accessToken").asText();
    }

    private ResponseEntity<JsonNode> call(String path, Object body, String token, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", key);
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(BASE + path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> submit(JsonNode body, String token, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        headers.setBearerAuth(token);
        headers.set("Idempotency-Key", key);
        headers.set("X-Caller-Service", "m2-room");
        return http.exchange(BASE + "/audit-events", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
