package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
@Import(SmtpDeliveryTest.Time.class)
class SmtpDeliveryTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    static final TestSmtpServer SMTP = new TestSmtpServer();
    static final Instant FALLBACK_TIME = Instant.parse("2026-11-26T02:03:15.451004Z");
    static final AtomicReference<Instant> FIXED_TIME = new AtomicReference<>();
    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean @Primary Clock smtpClock() {
            return new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return this; }
                public Instant instant() {
                    Instant fixed = FIXED_TIME.get();
                    return fixed == null ? Clock.systemUTC().instant() : fixed;
                }
            };
        }
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        ID.properties(r); r.add("notify.smtp.host", () -> "127.0.0.1");
        r.add("notify.smtp.port", SMTP::port); r.add("notify.smtp.from", () -> "sender@example.invalid");
        r.add("notify.smtp.starttls", () -> false);
    }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @AfterAll static void closeFixtures() throws Exception {
        try { ID.server.stop(0); } finally { SMTP.close(); }
    }
    @BeforeEach void prepare() {
        FIXED_TIME.set(null);
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        SMTP.reject = false; SMTP.onData = () -> { }; SMTP.messages.clear(); SMTP.recipients.clear();
        jdbc.update("INSERT INTO notify_template(code,name,subject,body,variables) "
                + "VALUES ('SMTP_TEST','SMTP','SMTP subject','SMTP body','[]') ON CONFLICT (code) DO NOTHING");
    }
    @Test void req_d_013_realSmtpUsesEmailAddressesAndCommitsBeforeExternalSend() {
        var committed = new AtomicBoolean();
        SMTP.onData = () -> {
            // SMTP 阻塞时，独立数据库事务仍必须能取得已经提交的消息行。
            jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) conn -> {
                conn.setAutoCommit(false);
                try (var stmt = conn.createStatement()) {
                    stmt.execute("SET LOCAL lock_timeout='500ms'");
                    var rows = stmt.executeQuery("SELECT message_id FROM notify_message WHERE biz_key='smtp-success' FOR UPDATE");
                    committed.set(rows.next()); conn.rollback();
                } finally { conn.setAutoCommit(true); }
                return null;
            });
        };
        var result = post("smtp-success", "EMAIL", 12, true);
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        assertThat(result.getBody().get("status")).isEqualTo("SENT");
        assertThat(committed.get()).isTrue();
        assertThat(SMTP.recipients).containsExactly("RCPT TO:<recipient12@example.invalid>");
        assertThat(SMTP.messages).hasSize(1);
        assertThat(SMTP.messages.get(0)).contains("SMTP subject", "SMTP body", "text/plain");
        assertThat(post("smtp-success", "EMAIL", 12, true).getStatusCode().value()).isEqualTo(200);
        assertThat(SMTP.messages).hasSize(1);
    }
    @Test void req_d_014_workflowUsesSamePlainLanguageForInboxAndSmtpAndKeepsOldPayloads() throws Exception {
        var variables = new java.util.HashMap<String, String>(Map.of(
                "bookingId","18","roomId","7","action","APPROVED","status","APPROVAL_PENDING_SYNC",
                "level","0","timeFrom","2026-11-26T01:00:00Z","timeTo","2026-11-26T02:00:00Z",
                "roomName","教学楼 701"));
        var result = workflowMessage("m2-room:record:9001:user:83", variables, "EMAIL");
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        var sent = result.getBody();
        assertThat(sent.get("subject")).isEqualTo("终审通过，正在确认教室");
        assertThat((String)sent.get("body")).contains("教学楼 701", "09:00", "10:00", "北京时间")
                .doesNotContain("APPROVAL_PENDING_SYNC");
        var mail = new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties()),
                new java.io.ByteArrayInputStream(SMTP.messages.get(0).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(mail.getSubject()).isEqualTo(sent.get("subject"));
        assertThat(mail.getContent().toString().trim()).isEqualTo(sent.get("body"));
        variables.remove("roomName");
        variables.put("action","SYNC_CONFIRMED");
        variables.put("status","APPROVED");
        var old = workflowMessage("m2-room:record:9002:user:83", variables, "LOG");
        assertThat(old.getBody()).containsEntry("subject","教室已为你预留");
        assertThat((String)old.getBody().get("body")).contains("教室 #7");
        String previous=jdbc.queryForObject("SELECT subject FROM notify_template WHERE code='M2_WORKFLOW_EVENT'",String.class);
        jdbc.update("UPDATE notify_template SET subject='自定义教室申请 ${bookingId}' WHERE code='M2_WORKFLOW_EVENT'");
        try {
            var custom = workflowMessage("m2-room:record:9003:user:83", variables, "LOG");
            assertThat(custom.getBody()).containsEntry("subject","自定义教室申请 18");
        } finally {
            jdbc.update("UPDATE notify_template SET subject=? WHERE code='M2_WORKFLOW_EVENT'",previous);
        }
    }
    private ResponseEntity<Map> workflowMessage(String key, Map<String,String> variables, String channel) {
        var h = new HttpHeaders();
        h.setBearerAuth(ID.token(72,"m2-room")); h.set("X-Caller-Service","m2-room");
        h.set("Idempotency-Key",key);
        return http.exchange("/api/d/notify/v1/messages",HttpMethod.POST,new HttpEntity<>(Map.of(
                "bizKey",key,"templateCode","M2_WORKFLOW_EVENT","channel",channel,
                "recipients",List.of(Map.of("userId",83,"email","recipient83@example.invalid")),
                "variables",variables),h),Map.class);
    }
    @Test void req_d_013_autoConsumesPreferenceAndFailureFallsBackWithTrace() {
        FIXED_TIME.set(FALLBACK_TIME);
        var preference = new HttpHeaders(); preference.setBearerAuth(ID.token(32, null));
        preference.set("Idempotency-Key", "smtp-preference");
        assertThat(http.exchange("/api/d/notify/v1/preferences", HttpMethod.PUT,
                new HttpEntity<>(Map.of("channels", List.of("EMAIL", "LOG")), preference), Map.class)
                .getStatusCode().value()).isEqualTo(200);
        SMTP.reject = true;
        var result = post("smtp-fallback", "AUTO", 32, true);
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        assertThat(result.getBody().get("status")).isEqualTo("SENT");
        assertThat(result.getBody().get("channel")).isEqualTo("LOG");
        List<Map> attempts = attempts((String) result.getBody().get("messageId"), 32);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0)).containsEntry("channel", "EMAIL").containsEntry("success", false);
        assertThat(attempts.get(1)).containsEntry("channel", "LOG").containsEntry("success", true);
        assertThat(attempts.get(0)).containsEntry("error", "SMTP投递失败");
        assertThat(attempts).allSatisfy(attempt ->
                assertThat(attempt.get("attemptedAt")).isEqualTo(FALLBACK_TIME.toString()));
        // SMTP 诊断只检查错误或文本字段；时间戳可以合法包含数字451。
        assertThat(attempts).allSatisfy(attempt -> assertNoTransportLeak(attempt.get("error")));
        for (String field : List.of("subject", "body", "lastError")) {
            assertNoTransportLeak(result.getBody().get(field));
        }
    }
    @Test void req_d_017_explicitEmailFailureIsDurableAndNeverSilentlyFallsBack() {
        SMTP.reject = true;
        var result = post("smtp-explicit-fail", "EMAIL", 43, true);
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        assertThat(result.getBody()).containsEntry("status", "FAILED").containsEntry("channel", "EMAIL");
        assertThat(result.getBody().get("nextRetryAt")).isNotNull();
        assertThat(attempts((String) result.getBody().get("messageId"), 43)).hasSize(1);
    }
    @Test void req_d_013_autoWithoutEmailAddressSkipsSmtp() {
        var result = post("smtp-no-address", "AUTO", 54, false);
        assertThat(result.getBody().get("status")).isEqualTo("SENT");
        assertThat(SMTP.messages).isEmpty();
        assertThat(attempts((String) result.getBody().get("messageId"), 54)).hasSize(1);
    }
    @Test void req_d_017_smtpRetryUsesDurableClaimAndCannotDuplicateConcurrentWorkers() throws Exception {
        SMTP.reject = true;
        var failed = post("smtp-retry", "EMAIL", 65, true);
        String id = (String) failed.getBody().get("messageId");
        jdbc.update("UPDATE notify_message SET next_retry_at=now()-interval '1 second' WHERE message_id=?", id);
        SMTP.reject = false;
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        SMTP.onData = () -> {
            entered.countDown();
            try { assertThat(release.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
        };
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> external.deliver(id));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            pool.submit(() -> external.deliver(id)).get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT attempt_count FROM notify_message WHERE message_id=?",
                    Integer.class, id)).isEqualTo(2);
            release.countDown();
            first.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(SMTP.messages).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT status FROM notify_message WHERE message_id=?",
                    String.class, id)).isEqualTo("SENT");
            assertThat(attempts(id, 65)).hasSize(2);
        } finally { release.countDown(); pool.shutdownNow(); }
    }
    @Test void req_d_015_scheduledSmtpNeverSendsBeforeDueAndThenDelivers() {
        var h = new HttpHeaders(); h.setBearerAuth(ID.token(71, "m1-seat"));
        h.set("X-Caller-Service", "m1-seat"); h.set("Idempotency-Key", "smtp-scheduled");
        var response = http.exchange("/api/d/notify/v1/messages", HttpMethod.POST,
                new HttpEntity<>(Map.of("bizKey", "smtp-scheduled", "templateCode", "SMTP_TEST", "channel", "EMAIL",
                        "scheduledAt", "2099-01-01T00:00:00Z",
                        "recipients", List.of(Map.of("userId", 76, "email", "recipient76@example.invalid")),
                        "variables", Map.of()), h), Map.class);
        assertThat(response.getBody().get("status")).isEqualTo("SCHEDULED");
        String id = (String) response.getBody().get("messageId");
        external.deliver(id);
        assertThat(SMTP.messages).isEmpty();
        jdbc.update("UPDATE notify_message SET scheduled_at=now()-interval '1 second' WHERE message_id=?", id);
        external.deliver(id);
        assertThat(SMTP.messages).hasSize(1);
        assertThat(attempts(id, 76)).hasSize(1);
    }
    @Autowired com.fudan.csp.dnotify.application.ExternalDelivery external;
    @Test void req_d_017_exhaustedSmtpFailureIsNotManuallyRedeliveredByWorker() {
        SMTP.reject = true;
        var response = post("smtp-exhausted", "EMAIL", 87, true);
        String id = (String) response.getBody().get("messageId");
        jdbc.update("UPDATE notify_message SET attempt_count=6,next_retry_at=NULL WHERE message_id=?", id);
        SMTP.reject = false;
        external.deliver(id);
        assertThat(SMTP.messages).isEmpty();
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM notify_message WHERE message_id=?",
                Integer.class, id)).isEqualTo(6);
    }
    private ResponseEntity<Map> post(String key, String channel, int user, boolean email) {
        var h = new HttpHeaders(); h.setBearerAuth(ID.token(71, "m1-seat"));
        h.set("X-Caller-Service", "m1-seat"); h.set("Idempotency-Key", key);
        Map<String, Object> recipient = email ? Map.of("userId", user, "email", "recipient" + user + "@example.invalid")
                : Map.of("userId", user);
        return http.exchange("/api/d/notify/v1/messages", HttpMethod.POST, new HttpEntity<>(Map.of(
                "bizKey", key, "templateCode", "SMTP_TEST", "channel", channel,
                "recipients", List.of(recipient), "variables", Map.of()), h), Map.class);
    }
    private List<Map> attempts(String id, long user) {
        var h = new HttpHeaders(); h.setBearerAuth(ID.token(user, null));
        var response = http.exchange("/api/d/notify/v1/messages/" + id + "/attempts", HttpMethod.GET,
                new HttpEntity<>(h), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(response.getBody(),
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map>>() { });
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }
    private void assertNoTransportLeak(Object text) {
        assertThat(String.valueOf(text)).doesNotContain("recipient32", "example.invalid", "451");
    }
}
