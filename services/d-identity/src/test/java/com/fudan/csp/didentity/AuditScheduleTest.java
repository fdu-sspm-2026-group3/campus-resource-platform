package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties={"d-identity.audit.scheduler-enabled=true","d-identity.audit.poll-ms=50"})
@Testcontainers
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
class AuditScheduleTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired JdbcTemplate jdbc;

    @Test
    void req_d_004_actualSchedulerProjectsCommittedInboxWithoutManualDelivery() {
        long sender=jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.admin'",Long.class);
        String payload="""
                {"eventId":"scheduler-event","service":"m1-seat","actorId":null,"actorType":"SYSTEM",
                 "action":"TEST","resourceType":"ROOM","resourceId":"2",
                 "occurredAt":"2026-11-25T10:00:00+08:00","requestId":"b3f1c2a4-0000-4000-8000-000000000001"}
                """;
        jdbc.update("INSERT INTO audit_inbox(event_id,service_code,submitter_id,request_hash,payload) "
                +"VALUES ('scheduler-event','m1-seat',?,repeat('a',64),CAST(? AS jsonb))",sender,payload);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event "
                        +"WHERE event_id='scheduler-event'",Long.class)).isEqualTo(1));
        assertThat(jdbc.queryForObject("SELECT processed_at IS NOT NULL FROM audit_inbox "
                +"WHERE event_id='scheduler-event'",Boolean.class)).isTrue();
    }
}
