package com.fudan.csp.dnotify;

import com.fudan.csp.dnotify.application.ScheduledDispatcher;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "notify.dispatch-interval-ms=3600000",
        "notify.dispatch-initial-delay-ms=3600000"
})
@Import(ScheduledFailureRecoveryTest.Infrastructure.class)
@Testcontainers
class ScheduledFailureRecoveryTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired JdbcTemplate jdbc;
    @Autowired ScheduledDispatcher dispatcher;
    @Autowired TestClock clock;
    @Autowired RecoveringChannel channel;
    @Autowired TestRestTemplate rest;

    static class TestClock extends Clock {
        private Instant time = Instant.parse("2026-11-20T09:00:00Z");
        void advanceTo(Instant time) { this.time = time; }
        @Override public Instant instant() { return time; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    static class RecoveringChannel implements NotificationChannel {
        final AtomicInteger deliveries = new AtomicInteger();
        boolean recovered;
        boolean throwsException;
        boolean blocking;
        CountDownLatch entered;
        CountDownLatch secondEntered;
        CountDownLatch release;
        @Override public Channel channel() { return Channel.EMAIL; }
        @Override public DeliveryResult send(DeliveryTarget target) {
            int count = deliveries.incrementAndGet();
            if (blocking) {
                entered.countDown();
                if (count > 1) secondEntered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) return DeliveryResult.failure("fixture timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return DeliveryResult.failure("fixture interrupted");
                }
            }
            if (throwsException) throw new IllegalStateException("fixture transport failure");
            return recovered ? DeliveryResult.ok() : DeliveryResult.failure("fixture unavailable");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean @Primary TestClock testClock() { return new TestClock(); }
        @Bean RecoveringChannel recoveringChannel() { return new RecoveringChannel(); }
    }

    @BeforeEach void prepare() {
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'p6:scheduled:%'");
        clock.advanceTo(Instant.parse("2026-11-20T09:00:00Z"));
        channel.recovered = false;
        channel.throwsException = false;
        channel.deliveries.set(0);
        channel.blocking = false;
        channel.entered = new CountDownLatch(1);
        channel.secondEntered = new CountDownLatch(1);
        channel.release = new CountDownLatch(1);
    }

    @Test void req_d_017_scheduledFailureRetriesAfterRecoveryWithoutDuplicateDelivery() {
        insert("recover", "EMAIL");
        dispatcher.dispatchDue();
        assertThat(state("recover").get("status")).isEqualTo("FAILED");
        assertThat(attempts("recover")).isEqualTo(1);
        Instant retry = retryAt("recover");
        assertThat(retry).as("Scheduled failures must enter the durable retry queue").isAfter(clock.instant());

        dispatcher.dispatchDue();
        assertThat(channel.deliveries.get()).as("Not due yet").isEqualTo(1);
        channel.recovered = true;
        clock.advanceTo(retry);
        dispatcher.dispatchDue();
        assertThat(state("recover").get("status")).isEqualTo("SENT");
        assertThat(attempts("recover")).isEqualTo(2);
        assertThat(retryAt("recover")).isNull();
        assertThat(jdbc.queryForObject("SELECT sent_at FROM notify_message WHERE biz_key=?",
                java.sql.Timestamp.class, "p6:scheduled:recover").toInstant()).isEqualTo(retry);
        dispatcher.dispatchDue();
        assertThat(channel.deliveries.get()).isEqualTo(2);
    }

    @Test void req_d_017_missingScheduledChannelIsQueuedAndBacksOff() {
        insert("missing", "WECHAT");
        dispatcher.dispatchDue();
        assertThat(state("missing").get("status")).isEqualTo("FAILED");
        assertThat(attempts("missing")).as("The first failed attempt counts too").isEqualTo(1);
        Instant retry = retryAt("missing");
        assertThat(retry).isAfter(clock.instant());
        clock.advanceTo(retry);
        dispatcher.dispatchDue();
        assertThat(attempts("missing")).isEqualTo(2);
        assertThat(retryAt("missing")).isAfter(retry);
        assertThat(state("missing").get("last_error").toString()).contains("WECHAT");
    }

    @Test void req_d_017_transportExceptionDoesNotRollbackOtherScheduledMessages() {
        insert("throws", "EMAIL");
        insert("other", "LOG");
        channel.throwsException = true;
        assertThatCode(dispatcher::dispatchDue).doesNotThrowAnyException();
        assertThat(state("throws").get("status")).isEqualTo("FAILED");
        assertThat(attempts("throws")).isEqualTo(1);
        assertThat(retryAt("throws")).isAfter(clock.instant());
        assertThat(state("other").get("status")).isEqualTo("SENT");
        assertThat(attempts("other")).isEqualTo(1);
    }

    @Test void req_d_015_concurrentDispatchersClaimDueMessageOnlyOnce() throws Exception {
        assertSingleClaim("concurrent", false);
    }

    @Test void req_d_017_concurrentDispatchersClaimRetryOnlyOnce() throws Exception {
        assertSingleClaim("concurrentRetry", true);
    }

    @Test void req_d_015_cancellationDuringDeliveryCannotOverwriteSentState() throws Exception {
        insert("cancelRace", "EMAIL");
        channel.blocking = true;
        channel.recovered = true;
        var workers = Executors.newFixedThreadPool(2);
        try {
            var dispatch = workers.submit(dispatcher::dispatchDue);
            assertThat(channel.entered.await(5, TimeUnit.SECONDS)).isTrue();
            var cancel = workers.submit(() -> rest.exchange(
                    "/api/d/notify/v1/messages/ntf_p6_cancelRace", HttpMethod.DELETE, null, Map.class));
            // Observe the actual PostgreSQL lock wait before permitting delivery to commit.
            await().atMost(5, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE pid <> pg_backend_pid() AND wait_event_type='Lock'
                      AND query LIKE '%notify_message%'
                    """, Integer.class) > 0);
            channel.release.countDown();
            dispatch.get(10, TimeUnit.SECONDS);
            var response = cancel.get(10, TimeUnit.SECONDS);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(state("cancelRace").get("status")).isEqualTo("SENT");
            assertThat(jdbc.queryForObject("SELECT sent_at FROM notify_message WHERE biz_key=?",
                    java.sql.Timestamp.class, "p6:scheduled:cancelRace").toInstant()).isEqualTo(clock.instant());
            assertThat(attempts("cancelRace")).isEqualTo(1);
            assertThat(channel.deliveries.get()).isEqualTo(1);
            dispatcher.dispatchDue();
            assertThat(channel.deliveries.get()).isEqualTo(1);
        } finally {
            channel.release.countDown();
            workers.shutdownNow();
        }
    }

    private void assertSingleClaim(String suffix, boolean retry) throws Exception {
        insert(suffix, "EMAIL");
        if (retry) {
            jdbc.update("""
                    UPDATE notify_message SET status='FAILED',attempt_count=1,next_retry_at=scheduled_at
                    WHERE biz_key=?
                    """, "p6:scheduled:" + suffix);
        }
        channel.blocking = true;
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(dispatcher::dispatchDue);
            assertThat(channel.entered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(dispatcher::dispatchDue);
            channel.secondEntered.await(2, TimeUnit.SECONDS);
            channel.release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertThat(channel.deliveries.get()).as("Concurrent workers must not redeliver").isEqualTo(1);
            assertThat(attempts(suffix)).isEqualTo(retry ? 2 : 1);
            assertThat(state(suffix).get("status")).isEqualTo("FAILED");
            assertThat(retryAt(suffix)).isAfter(clock.instant());
        } finally {
            channel.release.countDown();
            workers.shutdownNow();
        }
    }

    private void insert(String suffix, String channelName) {
        jdbc.update("""
                INSERT INTO notify_message
                  (message_id,biz_key,template_code,channel,status,recipients,variables,
                   subject_rendered,body_rendered,request_fingerprint,scheduled_at,created_at,updated_at)
                VALUES (?,?,'P6_SCHEDULED',?,'SCHEDULED','[{"userId":17}]'::jsonb,'{}'::jsonb,
                        'fixture subject','fixture body','fixture fingerprint',?,?,?)
                """, "ntf_p6_" + suffix, "p6:scheduled:" + suffix, channelName,
                java.sql.Timestamp.from(clock.instant()), java.sql.Timestamp.from(clock.instant()),
                java.sql.Timestamp.from(clock.instant()));
    }
    private Map<String,Object> state(String suffix) {
        return jdbc.queryForMap("SELECT status,last_error FROM notify_message WHERE biz_key=?", "p6:scheduled:" + suffix);
    }
    private int attempts(String suffix) {
        return jdbc.queryForObject("SELECT attempt_count FROM notify_message WHERE biz_key=?", Integer.class, "p6:scheduled:" + suffix);
    }
    private Instant retryAt(String suffix) {
        var value = jdbc.queryForObject("SELECT next_retry_at FROM notify_message WHERE biz_key=?",
                java.sql.Timestamp.class, "p6:scheduled:" + suffix);
        return value == null ? null : value.toInstant();
    }
}
