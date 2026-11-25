package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import com.fudan.csp.dnotify.application.ScheduledDispatcher;
import java.sql.Timestamp;
import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "notify.dispatch-interval-ms=3600000", "notify.dispatch-initial-delay-ms=3600000"})
@Testcontainers @Import(ScheduledSmtpBoundaryTest.Time.class)
class ScheduledSmtpBoundaryTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    static final TestSmtpServer SMTP = new TestSmtpServer();
    static final Instant NOW = Instant.parse("2026-11-25T02:00:00Z");
    static final AtomicReference<Instant> INSTANT = new AtomicReference<>(NOW);
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        ID.properties(r); r.add("notify.smtp.host", () -> "127.0.0.1");
        r.add("notify.smtp.port", SMTP::port); r.add("notify.smtp.from", () -> "sender@example.invalid");
        r.add("notify.smtp.starttls", () -> false);
    }
    @AfterAll static void close() throws Exception { ID.server.stop(0); SMTP.close(); }
    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean @Primary Clock smtpClock() {
            return new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return this; }
                public Instant instant() { return INSTANT.get(); }
            };
        }
    }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ScheduledDispatcher dispatcher;

    @Test void req_d_015_schedulerCommitsBeforeSmtpAndDeliversOnlyAtDueTime() {
        INSTANT.set(NOW);
        jdbc.update("INSERT INTO notify_template(code,name,subject,body,variables)"
                + " VALUES('SCHEDULER_SMTP','SMTP','scheduled subject','scheduled body','[]') ON CONFLICT DO NOTHING");
        var headers = new HttpHeaders(); headers.setBearerAuth(ID.token(71, "m1-seat"));
        headers.set("X-Caller-Service", "m1-seat"); headers.set("Idempotency-Key", "scheduler-smtp");
        var response = http.exchange("/api/d/notify/v1/messages", HttpMethod.POST,
                new HttpEntity<>(Map.of("bizKey", "scheduler-smtp", "templateCode", "SCHEDULER_SMTP",
                        "channel", "EMAIL", "scheduledAt", NOW.plusSeconds(60).toString(),
                        "recipients", List.of(Map.of("userId", 101, "email", "recipient101@example.invalid")),
                        "variables", Map.of()), headers), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        String id = (String) response.getBody().get("messageId");
        dispatcher.dispatchDue();
        assertThat(SMTP.messages).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM notify_message WHERE message_id=?", String.class, id))
                .isEqualTo("SCHEDULED");
        var committed = new AtomicBoolean();
        SMTP.onData = () -> jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("SELECT message_id FROM notify_message WHERE message_id=? FOR UPDATE")) {
                try (var setup = connection.createStatement()) { setup.execute("SET LOCAL lock_timeout='500ms'"); }
                statement.setString(1, id);
                try (var rows = statement.executeQuery()) { committed.set(rows.next()); }
                connection.rollback();
            } finally { connection.setAutoCommit(true); }
            return null;
        });
        INSTANT.set(NOW.plusSeconds(60));
        dispatcher.dispatchDue();
        assertThat(committed.get()).isTrue();
        assertThat(SMTP.messages).hasSize(1);
        assertThat(SMTP.recipients).containsExactly("RCPT TO:<recipient101@example.invalid>");
        var row = jdbc.queryForMap("SELECT status,attempt_count,sent_at FROM notify_message WHERE message_id=?", id);
        assertThat(row).containsEntry("status", "SENT").containsEntry("attempt_count", 1)
                .containsEntry("sent_at", Timestamp.from(INSTANT.get()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_delivery_attempt WHERE message_id=?",
                Integer.class, id)).isOne();
        dispatcher.dispatchDue();
        assertThat(SMTP.messages).hasSize(1);
    }
}
