package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import com.fudan.csp.dnotify.application.ScheduledDispatcher;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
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

/** Real scheduler persistence and HTTP attempt projection with a controllable transport boundary. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "notify.dispatch-interval-ms=3600000", "notify.dispatch-initial-delay-ms=3600000"})
@Testcontainers @Import(ScheduledRoutingBoundaryTest.Transport.class)
class ScheduledRoutingBoundaryTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    static final Instant NOW = Instant.parse("2026-11-25T02:00:00Z");
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { ID.properties(r); }
    @AfterAll static void close() { ID.server.stop(0); }
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired ScheduledDispatcher dispatcher;
    @Autowired EmailTransport email;
    @Autowired LogTransport log;

    static class EmailTransport implements NotificationChannel {
        boolean success;
        final List<DeliveryTarget> deliveries = new ArrayList<>();
        public Channel channel() { return Channel.EMAIL; }
        public DeliveryResult send(DeliveryTarget target) {
            deliveries.add(target);
            return success ? DeliveryResult.ok() : DeliveryResult.failure("new transport failure");
        }
    }
    static class LogTransport implements NotificationChannel {
        final List<DeliveryTarget> deliveries = new ArrayList<>();
        public Channel channel() { return Channel.LOG; }
        public DeliveryResult send(DeliveryTarget target) { deliveries.add(target); return DeliveryResult.ok(); }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class Transport {
        @Bean @Primary Clock routingClock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
        @Bean EmailTransport emailTransport() { return new EmailTransport(); }
        @Bean LogTransport logTransport() { return new LogTransport(); }
    }
    @BeforeEach void reset() {
        jdbc.update("DELETE FROM notify_delivery_attempt");
        jdbc.update("DELETE FROM notify_message");
        jdbc.update("DELETE FROM notify_channel_preference");
        jdbc.update("UPDATE notify_channel_config SET enabled=true,priority=CASE code WHEN 'EMAIL' THEN 0 ELSE 10 END");
        email.success = false; email.deliveries.clear(); log.deliveries.clear();
    }
    @Test void req_d_017_scheduledAutoFallbackKeepsAddressesChannelAndEveryAttempt() {
        String id = insert("fallback", "AUTO", 0);
        dispatcher.dispatchDue();
        assertThat(row(id)).containsEntry("status", "SENT").containsEntry("channel", "LOG")
                .containsEntry("attempt_count", 1).containsEntry("last_error", null).containsEntry("next_retry_at", null);
        assertThat(row(id).get("updated_at")).isEqualTo(Timestamp.from(NOW));
        assertThat(row(id).get("sent_at")).isEqualTo(Timestamp.from(NOW));
        assertThat(email.deliveries).hasSize(1);
        assertThat(email.deliveries.get(0).addresses()).containsExactly("recipient101@example.invalid");
        assertThat(log.deliveries).hasSize(1);
        assertThat(log.deliveries.get(0).addresses()).containsExactly("recipient101@example.invalid");
        var attempts = attempts(id);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0)).containsEntry("sequence", 1).containsEntry("channel", "EMAIL").containsEntry("success", false);
        assertThat(attempts.get(1)).containsEntry("sequence", 2).containsEntry("channel", "LOG").containsEntry("success", true);
        dispatcher.dispatchDue();
        assertThat(email.deliveries).hasSize(1);
        assertThat(log.deliveries).hasSize(1);
    }
    @Test void req_d_017_retrySuccessClearsOldFailureAndUpdatesDeliveryTime() {
        String id = insert("recovery", "EMAIL", 1);
        email.success = true;
        dispatcher.dispatchDue();
        assertThat(row(id)).containsEntry("status", "SENT").containsEntry("attempt_count", 2)
                .containsEntry("last_error", null).containsEntry("next_retry_at", null);
        assertThat(row(id).get("sent_at")).isEqualTo(Timestamp.from(NOW));
        assertThat(attempts(id)).hasSize(1);
    }
    @Test void req_d_017_sixthFailedAttemptStopsRetryAndKeepsNewestError() {
        String id = insert("exhausted", "EMAIL", 5);
        dispatcher.dispatchDue();
        assertThat(row(id)).containsEntry("status", "FAILED").containsEntry("attempt_count", 6)
                .containsEntry("last_error", "new transport failure").containsEntry("next_retry_at", null)
                .containsEntry("sent_at", null);
        assertThat(attempts(id)).hasSize(1);
        dispatcher.dispatchDue();
        assertThat(email.deliveries).hasSize(1);
    }
    private String insert(String suffix, String channel, int previousAttempts) {
        String id = "ntf_routing_" + suffix;
        jdbc.update("""
                INSERT INTO notify_message(message_id,biz_key,template_code,channel,requested_channel,status,
                    recipients,variables,subject_rendered,body_rendered,request_fingerprint,scheduled_at,
                    next_retry_at,attempt_count,last_error,sent_at,created_at,updated_at)
                VALUES (?,?,'ROUTING','EMAIL',?,?,
                    '[{"userId":101,"email":"recipient101@example.invalid"}]'::jsonb,'{}'::jsonb,
                    'routing subject','routing body','routing',?,?,?,?,?,?,?)
                """, id, id, channel, previousAttempts == 0 ? "SCHEDULED" : "FAILED",
                Timestamp.from(NOW), previousAttempts == 0 ? null : Timestamp.from(NOW),
                previousAttempts, "old transport failure", Timestamp.from(NOW.minusSeconds(60)),
                Timestamp.from(NOW.minusSeconds(120)), Timestamp.from(NOW.minusSeconds(120)));
        return id;
    }
    private Map<String,Object> row(String id) { return jdbc.queryForMap("SELECT * FROM notify_message WHERE message_id=?", id); }
    private List<Map> attempts(String id) {
        var headers = new HttpHeaders(); headers.setBearerAuth(ID.token(101, null));
        var response = http.exchange("/api/d/notify/v1/messages/" + id + "/attempts",
                HttpMethod.GET, new HttpEntity<>(headers), List.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }
}
