package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fudan.csp.m3ticket.infrastructure.TicketAuditRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Upgrade a real V8 database, preserving the original event rather than inventing a replacement. */
@Testcontainers
class SystemAuditActorMigrationTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private long ticket;

    @BeforeEach void prepareV8() {
        Flyway previous = flyway().target("8").cleanDisabled(false).load();
        previous.clean();
        previous.migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        ticket = jdbc.queryForObject("INSERT INTO tickets(ticket_no,status,room_id,category,description,"
                + "contact_phone,reporter_id) VALUES ('T20261126001','DISPATCHED',7,'LIGHTING',"
                + "'migration fixture','synthetic',12) RETURNING id", Long.class);
    }

    @ParameterizedTest @ValueSource(strings = {"PENDING", "DEAD"})
    void req_m3_009_upgradeRepairsOnlyMissingSystemActorAndFencesOldWorker(String status) throws Exception {
        long transition = transition("SYSTEM", "ESCALATE");
        ObjectNode original = payload(transition, "SYSTEM", "ESCALATE");
        long id = outbox(transition, status, original);
        var repository = new TicketAuditRepository(jdbc);
        var oldClaim = new TicketAuditRepository.Row(id, event(transition), original.toString(), 8, 4);
        flyway().load().migrate();

        JsonNode repaired = json.readTree(jdbc.queryForObject(
                "SELECT payload::text FROM m3_audit_outbox WHERE id=?", String.class, id));
        assertThat(repaired.has("actorId")).as("required SYSTEM actorId exists after upgrade").isTrue();
        assertThat(repaired.get("actorId").isNull()).isTrue();
        ((ObjectNode) repaired).remove("actorId");
        assertThat(repaired).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT status FROM m3_audit_outbox WHERE id=?", String.class, id))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT attempts FROM m3_audit_outbox WHERE id=?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT generation FROM m3_audit_outbox WHERE id=?", Long.class, id)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT next_retry_at<=now() FROM m3_audit_outbox WHERE id=?",
                Boolean.class, id)).isTrue();
        repository.finish(oldClaim, true, Instant.now());
        assertThat(jdbc.queryForObject("SELECT status FROM m3_audit_outbox WHERE id=?", String.class, id))
                .as("old generation cannot acknowledge the repaired event").isEqualTo("PENDING");

        Map<String, Object> once = row(id);
        try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement()) {
            statement.execute(new ClassPathResource("db/migration/V9__repair_unreceived_system_audit_actor.sql")
                    .getContentAsString(StandardCharsets.UTF_8));
        }
        assertThat(row(id)).as("the migration SQL itself is idempotent").isEqualTo(once);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_audit_outbox", Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions", Long.class)).isEqualTo(1);
    }

    @Test void req_m3_009_upgradeDoesNotRewriteSentUserMismatchedOrPresentActorSnapshots() throws Exception {
        Map<Long, Map<String, Object>> originalRows = new java.util.LinkedHashMap<>();
        for (String exclusion : new String[]{"SENT", "USER", "eventId", "resourceId", "action", "service",
                "resourceType", "actorType", "before", "after", "requestId", "occurredAt",
                "explicitNull", "wrongActor", "missingTransition"}) {
            String source = exclusion.equals("USER") ? "USER" : "SYSTEM";
            String action = source.equals("USER") ? "REASSIGN" : "ESCALATE";
            long transition = transition(source, action);
            ObjectNode snapshot = payload(transition, source, action);
            switch (exclusion) {
                case "eventId", "resourceId", "action", "service", "resourceType", "actorType" ->
                        snapshot.put(exclusion, "mismatch");
                case "before", "after" -> snapshot.set(exclusion, json.valueToTree(Map.of("status", "REPORTED")));
                case "requestId", "occurredAt" -> snapshot.remove(exclusion);
                case "explicitNull" -> snapshot.putNull("actorId");
                case "wrongActor" -> snapshot.put("actorId", 12);
                case "missingTransition" -> { transition += 1000; snapshot.put("eventId", event(transition)); }
                default -> { }
            }
            long id = outbox(transition, exclusion.equals("SENT") ? "SENT" : "DEAD", snapshot);
            originalRows.put(id, row(id));
        }
        flyway().load().migrate();
        for (var original : originalRows.entrySet()) {
            assertThat(row(original.getKey())).as("excluded outbox " + original.getKey()).isEqualTo(original.getValue());
        }
    }

    private org.flywaydb.core.api.configuration.FluentConfiguration flyway() {
        return Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    }
    private long transition(String source, String action) {
        return jdbc.queryForObject("INSERT INTO ticket_transitions(ticket_id,from_status,to_status,action,"
                + "source,operator_id,occurred_at) VALUES (?,'DISPATCHED','DISPATCHED',?,?,?,"
                + "'2026-11-26T00:00:00.123457Z') RETURNING id",
                Long.class, ticket, action, source, source.equals("SYSTEM") ? null : 12L);
    }
    private String event(long transition) { return "m3-ticket:transition:" + transition; }
    private ObjectNode payload(long transition, String source, String action) {
        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("eventId", event(transition)); snapshot.put("service", "m3-ticket");
        snapshot.put("actorType", source); snapshot.put("action", "TICKET_" + action);
        snapshot.put("resourceType", "TICKET"); snapshot.put("resourceId", String.valueOf(ticket));
        snapshot.set("before", json.valueToTree(Map.of("status", "DISPATCHED")));
        snapshot.set("after", json.valueToTree(Map.of("status", "DISPATCHED")));
        // Historical nanoseconds are intentionally preserved, not recomputed from the PG row.
        snapshot.put("occurredAt", "2026-11-26T00:00:00.123456789Z");
        snapshot.put("requestId", "legacy-original-request");
        snapshot.put("legacyExtra", "preserve all remaining JSON semantics");
        return snapshot;
    }
    private long outbox(long transition, String status, ObjectNode snapshot) {
        return jdbc.queryForObject("INSERT INTO m3_audit_outbox(event_id,payload,status,attempts,generation,"
                + "next_retry_at,last_error,created_at,updated_at) VALUES (?,?::jsonb,?,8,4,"
                + "'2026-11-27T00:00:00Z','legacy rejection','2026-11-26T00:00:00Z',"
                + "'2026-11-26T00:01:00Z') RETURNING id", Long.class, event(transition), snapshot.toString(), status);
    }
    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT id,event_id,payload::text,status,attempts,generation,next_retry_at,"
                + "last_error,created_at,updated_at FROM m3_audit_outbox WHERE id=?", id);
    }
}
