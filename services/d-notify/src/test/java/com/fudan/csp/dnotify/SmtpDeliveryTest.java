package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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
class SmtpDeliveryTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    static final TestSmtpServer SMTP = new TestSmtpServer();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        ID.properties(r); r.add("notify.smtp.host", () -> "127.0.0.1");
        r.add("notify.smtp.port", SMTP::port); r.add("notify.smtp.from", () -> "sender@example.invalid");
        r.add("notify.smtp.starttls", () -> false);
    }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void prepare() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        SMTP.reject = false; SMTP.onData = () -> { }; SMTP.messages.clear(); SMTP.recipients.clear();
        jdbc.update("INSERT INTO notify_template(code,name,subject,body,variables) "
                + "VALUES ('SMTP_TEST','SMTP','SMTP subject','SMTP body','[]') ON CONFLICT (code) DO NOTHING");
    }
    @Test void req_d_013_realSmtpUsesEmailAddressesAndCommitsBeforeExternalSend() {
        var committed = new AtomicBoolean();
        SMTP.onData = () -> {
            // A separate database transaction must acquire the row while SMTP is blocked here.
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
    @Test void req_d_013_autoConsumesPreferenceAndFailureFallsBackWithTrace() {
        var preference = new HttpHeaders(); preference.setBearerAuth(ID.token(32, null));
        preference.set("Idempotency-Key", "smtp-preference");
        assertThat(http.exchange("/api/d/notify/v1/preferences", HttpMethod.PUT,
                new HttpEntity<>(Map.of("channels", List.of("EMAIL", "LOG")), preference), Map.class)
                .getStatusCode().value()).isEqualTo(200);
        SMTP.reject = true;
        var result = post("smtp-fallback", "AUTO", 32, true);
        assertThat(result.getBody().get("status")).isEqualTo("SENT");
        assertThat(result.getBody().get("channel")).isEqualTo("LOG");
        List<Map> attempts = attempts((String) result.getBody().get("messageId"), 32);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0)).containsEntry("channel", "EMAIL").containsEntry("success", false);
        assertThat(attempts.get(1)).containsEntry("channel", "LOG").containsEntry("success", true);
        assertThat(attempts.toString()).doesNotContain("recipient32", "example.invalid", "451");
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
}
