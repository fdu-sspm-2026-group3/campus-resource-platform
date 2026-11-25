package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "notify.dispatch-interval-ms=3600000", "notify.dispatch-initial-delay-ms=3600000"
})
@Import(MessageReceiptPrecisionTest.Infrastructure.class)
@Testcontainers
class MessageReceiptPrecisionTest extends NotifyHttpTest {
    private static final String API = "/api/d/notify/v1/messages";
    private static final String ROUND_UP = "2026-11-23T03:34:42.759258812Z";
    private static final String ROUND_DOWN = "2026-11-23T03:34:42.157629084Z";
    private static final String NEXT_SECOND = "2026-11-23T03:34:42.999999812Z";

    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired MovingClock clock;
    @Autowired CountingChannel channel;

    @BeforeEach
    void prepare() {
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'p6:precision:%'");
        jdbc.update("UPDATE notify_channel_config SET enabled=TRUE WHERE code='EMAIL'");
        channel.deliveries.set(0);
        channel.successful = true;
    }

    @ParameterizedTest
    @ValueSource(strings = {ROUND_UP, ROUND_DOWN, NEXT_SECOND})
    void req_d_012_sentReceiptMatchesStoredTimesAndReplay(String time) {
        assertReceipt(time, "SENT");
    }

    @ParameterizedTest
    @ValueSource(strings = {ROUND_UP, ROUND_DOWN, NEXT_SECOND})
    void req_d_017_failedReceiptMatchesStoredRetryTimeAndReplay(String time) {
        channel.successful = false;
        assertReceipt(time, "FAILED");
    }

    @ParameterizedTest
    @ValueSource(strings = {ROUND_UP, ROUND_DOWN, NEXT_SECOND})
    void req_d_015_scheduledReceiptMatchesStoredScheduleAndReplay(String time) {
        assertReceipt(time, "SCHEDULED");
    }

    private void assertReceipt(String time, String status) {
        Instant now = Instant.parse(time);
        clock.advanceTo(now);
        String key = "p6:precision:" + status;
        var request = new HashMap<String, Object>();
        request.put("bizKey", key);
        request.put("templateCode", "TICKET_ACCEPTED");
        request.put("channel", "EMAIL");
        request.put("recipients", List.of(Map.of("userId", 606, "email", "fixture@example.invalid")));
        request.put("variables", Map.of("ticketNo", "P6-PRECISION-001", "rating", "4"));
        boolean scheduled = status.equals("SCHEDULED");
        if (scheduled) request.put("scheduledAt", now.plusSeconds(3600).toString());

        var created = post(key, request);
        assertThat(created.getStatusCode()).as("创建响应：%s", created.getBody())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(created.getBody()).containsEntry("status", status)
                .containsEntry("attemptCount", scheduled ? 0 : 1);

        // Replaying later must retain the stored receipt and never trigger another delivery.
        clock.advanceTo(now.plusSeconds(1));
        var replay = post(key, request);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(created.getBody());
        var queried = http.getForEntity(API + "/" + created.getBody().get("messageId"), Map.class);
        assertThat(queried.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(queried.getBody()).isEqualTo(created.getBody());

        var rows = jdbc.queryForList("""
                SELECT created_at,updated_at,sent_at,scheduled_at,next_retry_at,attempt_count,status
                FROM notify_message WHERE biz_key=?
                """, key);
        assertThat(rows).hasSize(1);
        var row = rows.get(0);
        assertThat(((Timestamp) row.get("created_at")).toInstant()).isNotEqualTo(now);
        assertStoredTime(created.getBody(), row, "createdAt", "created_at");
        assertStoredTime(created.getBody(), row, "updatedAt", "updated_at");
        assertStoredTime(created.getBody(), row, "sentAt", "sent_at");
        assertStoredTime(created.getBody(), row, "scheduledAt", "scheduled_at");
        assertStoredTime(created.getBody(), row, "nextRetryAt", "next_retry_at");
        assertThat(row).containsEntry("status", status)
                .containsEntry("attempt_count", scheduled ? 0 : 1);
        assertThat(channel.deliveries.get()).isEqualTo(scheduled ? 0 : 1);
        if (status.equals("SENT")) {
            assertThat(created.getBody().get("sentAt")).isEqualTo(created.getBody().get("createdAt"));
        } else {
            assertThat(created.getBody().get("sentAt")).isNull();
        }
        if (status.equals("FAILED")) {
            assertThat(Instant.parse((String) created.getBody().get("nextRetryAt"))).isAfter(now);
        }
        if (scheduled) {
            assertThat(Instant.parse((String) created.getBody().get("scheduledAt"))).isAfter(now);
        }
    }

    private void assertStoredTime(Map<?, ?> body, Map<String, Object> row, String field, String column) {
        var persisted = (Timestamp) row.get(column);
        var returned = (String) body.get(field);
        assertThat(returned == null ? null : Instant.parse(returned))
                .as("首次回执的 %s 必须等于 PostgreSQL 实际保存的时间", field)
                .isEqualTo(persisted == null ? null : persisted.toInstant());
    }

    private ResponseEntity<Map> post(String key, Map<String, Object> request) {
        var headers = new HttpHeaders();
        headers.set("Idempotency-Key", key);
        headers.set("X-Caller-Service", "m3-ticket");
        return http.postForEntity(API, new HttpEntity<>(request, headers), Map.class);
    }

    static class MovingClock extends Clock {
        private final AtomicReference<Instant> time = new AtomicReference<>(Instant.EPOCH);
        void advanceTo(Instant target) { time.set(target); }
        @Override public Instant instant() { return time.get(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }

    static class CountingChannel implements NotificationChannel {
        final AtomicInteger deliveries = new AtomicInteger();
        volatile boolean successful;
        @Override public Channel channel() { return Channel.EMAIL; }
        @Override public DeliveryResult send(DeliveryTarget target) {
            deliveries.incrementAndGet();
            return successful ? DeliveryResult.ok() : DeliveryResult.failure("fixture delivery failure");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean @Primary MovingClock movingClock() { return new MovingClock(); }
        @Bean CountingChannel countingChannel() { return new CountingChannel(); }
    }
}
