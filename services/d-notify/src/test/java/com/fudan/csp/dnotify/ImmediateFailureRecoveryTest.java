package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import com.fudan.csp.dnotify.application.ScheduledDispatcher;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "notify.dispatch-interval-ms=3600000", "notify.dispatch-initial-delay-ms=3600000"
})
@Import(ImmediateFailureRecoveryTest.Infrastructure.class)
@Testcontainers
class ImmediateFailureRecoveryTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired ScheduledDispatcher dispatcher;
    @Autowired MovingClock clock;
    @Autowired Transport channel;

    static class MovingClock extends Clock {
        private final AtomicReference<Instant> time = new AtomicReference<>(Instant.EPOCH);
        void advanceTo(Instant target) { time.set(target); }
        @Override public Instant instant() { return time.get(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    static class Transport implements NotificationChannel {
        final AtomicInteger attempts = new AtomicInteger();
        boolean throwsException;
        boolean recovered;
        @Override public Channel channel() { return Channel.EMAIL; }
        @Override public DeliveryResult send(DeliveryTarget target) {
            attempts.incrementAndGet();
            if (recovered) return DeliveryResult.ok();
            if (throwsException) throw new IllegalStateException("PRIVATE_TRANSPORT_TOKEN recipient@example.invalid");
            return null;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean @Primary MovingClock movingClock() { return new MovingClock(); }
        @Bean Transport transport() { return new Transport(); }
    }

    @BeforeEach void prepare() {
        clock.advanceTo(Instant.parse("2026-11-20T09:00:00Z"));
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'p6:immediate:%'");
        jdbc.update("""
                INSERT INTO notify_template (code,name,subject,body,variables)
                VALUES ('P6_IMMEDIATE','测试模板','测试标题','测试正文','[]'::jsonb)
                ON CONFLICT (code) DO NOTHING
                """);
        jdbc.update("UPDATE notify_channel_config SET enabled=TRUE WHERE code='EMAIL'");
        channel.attempts.set(0);
        channel.recovered = false;
    }

    @Test void req_d_017_immediateTransportExceptionPersistsAndRecovers() {
        assertRecovery("exception", true);
    }

    @Test void req_d_017_immediateNullResultPersistsAndRecovers() {
        assertRecovery("null", false);
    }

    private void assertRecovery(String suffix, boolean throwsException) {
        channel.throwsException = throwsException;
        String key = "p6:immediate:" + suffix;
        var accepted = post(key);
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(accepted.getBody().get("status")).isEqualTo("FAILED");
        assertThat(accepted.getBody().get("attemptCount")).isEqualTo(1);
        assertThat(accepted.getBody().get("sentAt")).isNull();
        assertThat(accepted.getBody().get("lastError").toString()).isNotBlank()
                .doesNotContain("PRIVATE_TRANSPORT_TOKEN", "recipient@example.invalid");
        String messageId = accepted.getBody().get("messageId").toString();
        var row = jdbc.queryForMap("SELECT status,attempt_count,next_retry_at FROM notify_message WHERE biz_key=?", key);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("attempt_count")).isEqualTo(1);
        Instant retry = ((java.sql.Timestamp) row.get("next_retry_at")).toInstant();
        assertThat(retry).isAfter(clock.instant());

        var replay = post(key);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody().get("messageId")).isEqualTo(messageId);
        assertThat(replay.getBody().get("status")).isEqualTo("FAILED");
        dispatcher.dispatchDue();
        assertThat(channel.attempts.get()).isEqualTo(1);
        channel.recovered = true;
        clock.advanceTo(retry);
        dispatcher.dispatchDue();
        var sent = rest.getForEntity("/api/d/notify/v1/messages/" + messageId, Map.class);
        assertThat(sent.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sent.getBody().get("status")).isEqualTo("SENT");
        assertThat(sent.getBody().get("attemptCount")).isEqualTo(2);
        assertThat(Instant.parse(sent.getBody().get("sentAt").toString())).isEqualTo(retry);
        assertThat(sent.getBody().get("nextRetryAt")).isNull();
        assertThat(sent.getBody().get("lastError")).isNull();
        dispatcher.dispatchDue();
        assertThat(channel.attempts.get()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message WHERE biz_key=?", Integer.class, key))
                .isEqualTo(1);
    }

    private ResponseEntity<Map> post(String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Idempotency-Key", key);
        return rest.exchange("/api/d/notify/v1/messages", HttpMethod.POST, new HttpEntity<>(Map.of(
                "bizKey", key, "templateCode", "P6_IMMEDIATE", "channel", "EMAIL",
                "recipients", List.of(Map.of("userId", 17, "email", "recipient@example.invalid")),
                "variables", Map.of()), headers), Map.class);
    }
}
