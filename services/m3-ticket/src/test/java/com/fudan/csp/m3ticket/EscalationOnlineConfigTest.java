package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m3ticket.application.EscalationService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(EscalationConfigFixture.Time.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class EscalationOnlineConfigTest {
    static final EscalationConfigFixture D = new EscalationConfigFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired JdbcTemplate jdbc;
    @Autowired EscalationService escalation;
    @Autowired TestRestTemplate http;
    @Autowired ApplicationContext context;
    @Autowired ScheduledAnnotationBeanPostProcessor schedules;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        D.identity.properties(registry);
        registry.add("m3.identity.service-token", () -> D.serviceToken);
        registry.add("m3.escalation.supervisor-user-id", () -> 9001);
        registry.add("m3.escalation.initial-delay-ms", () -> "3600000");
        registry.add("m3.outbox.initial-delay-ms", () -> "3600000");
        registry.add("m3.audit.initial-delay-ms", () -> "3600000");
        registry.add("spring.datasource.hikari.data-source-properties.ApplicationName", () -> "m3-online-config-test");
    }
    @AfterAll static void stop() { D.close(); }
    @BeforeEach void prepare() {
        jdbc.update("DELETE FROM m3_audit_outbox");
        TicketFixture.clear(jdbc);
        D.clock.instant = TicketFixture.NOW;
        D.values(120, 480, 1); D.configStatus = 200; D.authStatus = 200; D.granted = true;
        D.etag = null; D.entered = null; D.release = null; D.requests.clear();
    }

    @Test void req_d_005_bothThresholdVersionsRefreshForDirectAndScheduledScan() throws Exception {
        seed("DISPATCHED", 31 * 60);
        seed("IN_REPAIR", 241 * 60);
        assertThat(escalation.escalateDue(D.clock.instant())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox", Integer.class)).isZero();
        D.values(30, 240, 2);
        scheduled().run();
        assertEffects(2);
        assertThat(info().path("dispatch").path("version").asLong()).isEqualTo(2);
        assertThat(info().path("repair").path("version").asLong()).isEqualTo(2);
        for (var request : D.requests) {
            assertThat(request.authorization()).isEqualTo("Bearer " + D.serviceToken);
            assertThat(request.caller()).isEqualTo("m3-ticket");
            assertThat(java.util.UUID.fromString(request.trace())).isNotNull();
            if (request.path().equals("/authorize")) {
                JsonNode body = TicketFixture.JSON.readTree(request.body());
                assertThat(body.path("subjectId").asLong()).isEqualTo(91);
                assertThat(body.path("permission").asText()).isEqualTo("AUDIT_SUBMIT");
            } else {
                assertThat(request.method()).isEqualTo("GET");
                assertThat(request.path()).isIn("/configs/" + EscalationConfigFixture.key("dispatch"),
                        "/configs/" + EscalationConfigFixture.key("repair"));
            }
        }
        assertThat(D.requests.stream().filter(r -> r.path().startsWith("/configs/"))).hasSize(4);
    }

    @Test void req_m3_004_onlineDeadlinesIncludeExactBoundaryWithoutChangingStages() {
        D.values(5, 10, 1);
        seed("DISPATCHED", 5 * 60);
        seed("IN_REPAIR", 10 * 60);
        assertThat(escalation.escalateDue(D.clock.instant().minusNanos(1000))).isZero();
        assertThat(escalation.escalateDue(D.clock.instant())).isEqualTo(2);
        assertThat(escalation.escalateDue(D.clock.instant().plusSeconds(60))).isZero();
        assertEffects(2);
    }

    @Test void req_d_005_firstUnavailableKeepsDeploymentThresholdsAndVisibleDegradation() {
        D.configStatus = 503;
        seed("DISPATCHED", 31 * 60); seed("IN_REPAIR", 241 * 60);
        assertThat(escalation.escalateDue(D.clock.instant())).isEqualTo(2);
        assertEffects(2);
        assertThat(D.requests.stream().filter(r -> r.path().startsWith("/configs/"))).hasSize(6);
        JsonNode info = info();
        assertThat(info.path("dispatch").path("source").asText()).isEqualTo("DEPLOYMENT");
        assertThat(info.path("dispatch").path("degraded").asBoolean()).isTrue();
        assertThat(info.path("dispatch").path("seconds").asLong()).isEqualTo(1800);
        assertThat(info.path("repair").path("seconds").asLong()).isEqualTo(14400);
        assertThat(info.toString()).doesNotContain(D.serviceToken, "Authorization", "permissions");
    }

    @Test void req_d_005_lastGoodSurvivesOutageThenRecoversAtHigherVersion() {
        assertThat(escalation.escalateDue(D.clock.instant())).isZero();
        seed("DISPATCHED", 60 * 60); seed("IN_REPAIR", 300 * 60);
        D.configStatus = 503;
        assertThat(escalation.escalateDue(D.clock.instant())).isZero();
        assertThat(info().path("dispatch").path("source").asText()).isEqualTo("LAST_GOOD");
        assertThat(info().path("repair").path("version").asLong()).isEqualTo(1);
        D.configStatus = 200; D.values(30, 240, 2);
        assertThat(escalation.escalateDue(D.clock.instant())).isEqualTo(2);
        assertThat(info().path("dispatch").path("source").asText()).isEqualTo("IDENTITY");
        assertThat(info().path("dispatch").path("degraded").asBoolean()).isFalse();
        assertEffects(2);
    }

    @Test void req_d_005_badResponseCannotReplaceLastGoodOrBlockOtherKeyRefresh() {
        D.values(120, 480, 2); escalation.poll();
        seed("DISPATCHED", 60 * 60); seed("IN_REPAIR", 300 * 60);
        D.values(30, 240, 3);
        ((com.fasterxml.jackson.databind.node.ObjectNode) D.dispatch).put("value", "30");
        assertThat(escalation.escalateDue(D.clock.instant())).isEqualTo(1);
        assertThat(info().path("dispatch").path("version").asLong()).isEqualTo(2);
        assertThat(info().path("dispatch").path("degraded").asBoolean()).isTrue();
        assertThat(info().path("repair").path("version").asLong()).isEqualTo(3);
        assertEffects(1);
    }

    @Test void req_d_005_olderSameVersionChangedWrongKeyOrEtagNeverReplacesValidValue() {
        D.values(120, 480, 3); escalation.poll(); seed("DISPATCHED", 60 * 60);
        for (long version : List.of(2L, 3L)) {
            D.values(30, 480, version);
            assertThat(escalation.escalateDue(D.clock.instant())).isZero();
            assertThat(info().path("dispatch").path("version").asLong()).isEqualTo(3);
            assertThat(info().path("dispatch").path("degraded").asBoolean()).isTrue();
        }
        D.values(30, 480, 4);
        ((com.fasterxml.jackson.databind.node.ObjectNode) D.dispatch).put("key", "wrong");
        assertThat(escalation.escalateDue(D.clock.instant())).isZero();
        D.values(30, 480, 4); D.etag = "\"9\"";
        assertThat(escalation.escalateDue(D.clock.instant())).isZero();
        assertThat(info().path("dispatch").path("version").asLong()).isEqualTo(3);
    }

    @Test void req_d_005_revokedCurrentServicePermissionSkipsReadsAndKeepsLastGood() {
        escalation.poll(); D.requests.clear(); D.granted = false;
        seed("DISPATCHED", 60 * 60);
        assertThat(escalation.escalateDue(D.clock.instant())).isZero();
        assertThat(D.requests).hasSize(1);
        assertThat(D.requests.get(0).path()).isEqualTo("/authorize");
        assertThat(info().path("dispatch").path("source").asText()).isEqualTo("LAST_GOOD");
    }

    @Test void req_d_005_wrongOrUnsignedServiceCredentialNeverReachesConfig() throws Exception {
        Object client = context.getBean("escalationConfigClient");
        for (String token : List.of(D.identity.token("91"), D.token("m2-room"), "not-a-jwt")) {
            ReflectionTestUtils.setField(client, "token", token);
            escalation.poll();
            assertThat(D.requests).isEmpty();
            assertThat(info().path("dispatch").path("source").asText()).isEqualTo("DEPLOYMENT");
        }
    }

    @Test void req_d_005_invalidNumericOrMissingMetadataNeverReplacesAcceptedThreshold() {
        D.values(120, 480, 1); escalation.poll(); seed("DISPATCHED", 60 * 60);
        for (String invalid : List.of("0", "-1", "1.5", "2147483648", "null", "true", "\"30\"")) {
            D.values(30, 480, 2);
            ((com.fasterxml.jackson.databind.node.ObjectNode) D.dispatch)
                    .set("value", uncheckedJson(invalid));
            assertThat(escalation.escalateDue(D.clock.instant())).isZero();
            assertThat(info().path("dispatch").path("version").asLong()).isEqualTo(1);
            assertThat(info().path("dispatch").path("degraded").asBoolean()).isTrue();
        }
        for (String field : List.of("version", "updatedAt", "updatedBy")) {
            D.values(30, 480, 2);
            ((com.fasterxml.jackson.databind.node.ObjectNode) D.dispatch).remove(field);
            assertThat(escalation.escalateDue(D.clock.instant())).isZero();
            assertThat(info().path("dispatch").path("version").asLong()).isEqualTo(1);
        }
        D.values(30, 480, 2);
        assertThat(escalation.escalateDue(D.clock.instant())).isEqualTo(1);
        assertEffects(1);
    }

    @Test void req_d_005_positiveIntegerBoundariesRemainMinutesAndUseLongDurationArithmetic() {
        D.values(1, Integer.MAX_VALUE, 1);
        seed("DISPATCHED", 60); seed("IN_REPAIR", 300 * 60);
        assertThat(escalation.escalateDue(D.clock.instant())).isEqualTo(1);
        assertThat(info().path("dispatch").path("seconds").asLong()).isEqualTo(60);
        assertThat(info().path("repair").path("seconds").asLong()).isEqualTo(2147483647L * 60);
        assertEffects(1);
    }

    @Test void req_d_005_authenticationRejectionDoesNotRetryOrFetchConfigs() {
        escalation.poll(); D.requests.clear(); D.authStatus = 403;
        seed("DISPATCHED", 60 * 60);
        assertThat(escalation.escalateDue(D.clock.instant())).isZero();
        assertThat(D.requests).hasSize(1);
        assertThat(D.requests.get(0).path()).isEqualTo("/authorize");
        assertThat(info().path("dispatch").path("source").asText()).isEqualTo("LAST_GOOD");
    }

    @Test void req_d_005_parallelOnlinePollsStillCommitOneEffectPerStage() throws Exception {
        D.values(5, 10, 1); seed("DISPATCHED", 301); seed("IN_REPAIR", 601);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> { start.await(); escalation.poll(); return null; });
            var second = pool.submit(() -> { start.await(); escalation.poll(); return null; });
            start.countDown();
            first.get(10, TimeUnit.SECONDS); second.get(10, TimeUnit.SECONDS);
            assertEffects(2);
            assertThat(jdbc.queryForList("SELECT status FROM tickets ORDER BY id", String.class))
                    .containsExactly("DISPATCHED", "IN_REPAIR");
        } finally { pool.shutdownNow(); }
    }

    @Test void req_d_005_httpWaitHoldsNoPostgresTransactionAndBatchStillRollsBack() throws Exception {
        D.values(5, 10, 1); seed("DISPATCHED", 301); seed("IN_REPAIR", 601);
        D.entered = new CountDownLatch(1); D.release = new CountDownLatch(1);
        jdbc.execute("ALTER TABLE m3_outbox ADD CONSTRAINT test_online_reject CHECK (action <> 'NOTIFY_REPAIR_TIMEOUT')");
        var pool = Executors.newSingleThreadExecutor();
        try {
            var pending = pool.submit(() -> scheduled().run());
            assertThat(D.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()"
                    + " AND application_name='m3-online-config-test' AND pid<>pg_backend_pid()"
                    + " AND xact_start IS NOT NULL", Integer.class)).isZero();
            D.release.countDown(); D.release = null;
            assertThatThrownBy(() -> pending.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(org.springframework.dao.DataAccessException.class);
            assertEffects(0);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets WHERE dispatch_escalated_at IS NOT NULL"
                    + " OR repair_escalated_at IS NOT NULL", Integer.class)).isZero();
        } finally {
            D.release = null; pool.shutdownNow();
            jdbc.execute("ALTER TABLE m3_outbox DROP CONSTRAINT test_online_reject");
        }
        escalation.poll(); assertEffects(2);
    }

    private Runnable scheduled() {
        return schedules.getScheduledTasks().stream().map(task -> task.getTask().getRunnable())
                .filter(task -> task instanceof org.springframework.scheduling.support.ScheduledMethodRunnable method
                        && method.getMethod().getDeclaringClass() == EscalationService.class
                        && method.getMethod().getName().equals("poll")).findFirst().orElseThrow();
    }
    private JsonNode info() {
        var result = http.getForEntity("/actuator/info", JsonNode.class);
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        return result.getBody().path("m3EscalationConfig");
    }
    private JsonNode uncheckedJson(String text) {
        try { return TicketFixture.JSON.readTree(text); }
        catch (Exception invalid) { throw new IllegalStateException(invalid); }
    }
    private void assertEffects(int count) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE action='ESCALATE'",
                Integer.class)).isEqualTo(count);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox", Integer.class)).isEqualTo(count);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_audit_outbox", Integer.class)).isEqualTo(count);
    }
    private long seed(String status, long ageSeconds) {
        var since = D.clock.instant().minusSeconds(ageSeconds).atOffset(ZoneOffset.UTC);
        String number = "T20261106" + String.format("%03d", 600 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        return jdbc.queryForObject("INSERT INTO tickets(ticket_no,status,room_id,category,description,contact_phone,"
                + "reporter_id,assignee_id,room_block_active,dispatched_at,started_at)"
                + " VALUES (?, ?,7,'LIGHTING','测试灯管无法点亮','13000000000',"
                + "12,41,false,?,?) RETURNING id", Long.class, number, status,
                status.equals("DISPATCHED") ? since : null, status.equals("IN_REPAIR") ? since : null);
    }
}
