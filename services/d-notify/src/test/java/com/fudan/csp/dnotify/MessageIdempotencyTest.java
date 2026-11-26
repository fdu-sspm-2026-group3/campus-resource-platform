package com.fudan.csp.dnotify;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.dispatch-interval-ms=3600000")
@Import(MessageIdempotencyTest.Infrastructure.class)
@Testcontainers
class MessageIdempotencyTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired CountingChannel channel;

    static class CountingChannel implements NotificationChannel {
        final AtomicInteger deliveries = new AtomicInteger();
        volatile boolean block;
        CountDownLatch entered;
        CountDownLatch secondEntered;
        CountDownLatch release;
        @Override public Channel channel() { return Channel.EMAIL; }
        @Override public DeliveryResult send(DeliveryTarget target) {
            int count = deliveries.incrementAndGet();
            entered.countDown();
            if (count > 1) secondEntered.countDown();
            if (block) {
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        return DeliveryResult.failure("fixture release timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return DeliveryResult.failure("fixture interrupted");
                }
            }
            return DeliveryResult.ok();
        }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean CountingChannel countingChannel() { return new CountingChannel(); }
    }
    @BeforeEach void prepare() {
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'p6:idempotency:%'");
        jdbc.update("""
                INSERT INTO notify_template(code,name,subject,body,variables)
                VALUES ('P6_IDEMPOTENCY','fixture','subject','${a}','["a"]'::jsonb)
                ON CONFLICT (code) DO NOTHING
                """);
        channel.deliveries.set(0);
        channel.block = false;
        channel.entered = new CountDownLatch(1);
        channel.secondEntered = new CountDownLatch(1);
        channel.release = new CountDownLatch(1);
    }

    @Test void req_d_012_headerMismatchDoesNotPersistOrDeliver() {
        var body = request("header");
        var response = post(body, "different-key");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("code", "INVALID_ARGUMENT");
        assertThat(rows(body)).isZero();
        assertThat(channel.deliveries.get()).isZero();
    }
    @Test void req_d_012_scheduleParticipatesInFingerprint() {
        var body = request("schedule");
        body.put("scheduledAt", "2099-01-01T00:00:00Z");
        assertThat(post(body).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        body.put("scheduledAt", "2099-01-01T00:00:01Z");
        assertConflict(post(body));
        assertThat(rows(body)).isEqualTo(1);
        assertThat(channel.deliveries.get()).isZero();
    }
    @Test void req_d_012_delimitersCannotAliasDifferentVariables() {
        var body = request("delimiters");
        body.put("variables", Map.of("a", "one&b=two"));
        assertThat(post(body).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        body.put("variables", Map.of("a", "one", "b", "two"));
        assertConflict(post(body));
        assertThat(channel.deliveries.get()).isEqualTo(1);
    }
    @Test void req_d_012_recipientOrderAndTimeOffsetsAreCanonical() {
        var body = request("canonical");
        var recipients = new ArrayList<>(List.of(
                Map.of("userId", 17, "email", "a@example.invalid"),
                Map.of("userId", 17, "email", "b@example.invalid")));
        body.put("recipients", recipients);
        body.put("scheduledAt", "2099-01-01T08:00:00+08:00");
        var first = post(body);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        java.util.Collections.reverse(recipients);
        body.put("scheduledAt", "2099-01-01T00:00:00Z");
        var replay = post(body);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody().get("messageId")).isEqualTo(first.getBody().get("messageId"));
        assertThat(rows(body)).isEqualTo(1);
    }
    @Test void req_d_012_concurrentFirstRequestsOnlyDeliverOnce() throws Exception {
        var body = request("concurrent");
        channel.block = true;
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> post(body));
            assertThat(channel.entered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(() -> post(body));
            // 让第二个请求有机会到达发送边界；修复后它应等待数据库事务锁。
            channel.secondEntered.await(2, TimeUnit.SECONDS);
            channel.release.countDown();
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertThat(List.of(a.getStatusCode(), b.getStatusCode()))
                    .containsExactlyInAnyOrder(HttpStatus.ACCEPTED, HttpStatus.OK);
            assertThat(b.getBody().get("messageId")).isEqualTo(a.getBody().get("messageId"));
            assertThat(channel.deliveries.get()).isEqualTo(1);
            assertThat(rows(body)).isEqualTo(1);
        } finally {
            channel.release.countDown();
            workers.shutdownNow();
        }
    }
    @Test void req_d_012_legacyFingerprintReplaysWithoutRewritingReceipt() throws Exception {
        var body = request("legacy");
        var first = post(body);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String legacy = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("P6_IDEMPOTENCY|EMAIL|17:fixture@example.invalid:null|a=one".getBytes(StandardCharsets.UTF_8)));
        jdbc.update("UPDATE notify_message SET request_fingerprint=? WHERE biz_key=?",
                legacy, body.get("bizKey"));
        var replay = post(body);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody().get("messageId")).isEqualTo(first.getBody().get("messageId"));
        assertThat(channel.deliveries.get()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT request_fingerprint FROM notify_message WHERE biz_key=?",
                String.class, body.get("bizKey"))).isEqualTo(legacy);
    }
    private Map<String,Object> request(String suffix) {
        var body = new LinkedHashMap<String,Object>();
        body.put("bizKey", "p6:idempotency:" + suffix);
        body.put("templateCode", "P6_IDEMPOTENCY");
        body.put("channel", "EMAIL");
        body.put("recipients", List.of(Map.of("userId", 17, "email", "fixture@example.invalid")));
        body.put("variables", Map.of("a", "one"));
        return body;
    }
    private ResponseEntity<Map> post(Map<String,Object> body) {
        return post(body, (String) body.get("bizKey"));
    }
    private ResponseEntity<Map> post(Map<String,Object> body, String key) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        return http.postForEntity("/api/d/notify/v1/messages", new HttpEntity<>(body, headers), Map.class);
    }
    private int rows(Map<String,Object> body) {
        return jdbc.queryForObject("SELECT count(*) FROM notify_message WHERE biz_key=?",
                Integer.class, body.get("bizKey"));
    }
    private void assertConflict(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsEntry("code", "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
    }
}
