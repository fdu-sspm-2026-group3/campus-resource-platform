package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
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
class DeliveryAddressHttpTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    static final TestSmtpServer SMTP = new TestSmtpServer();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        ID.properties(r);
        r.add("notify.smtp.host", () -> "127.0.0.1"); r.add("notify.smtp.port", SMTP::port);
        r.add("notify.smtp.from", () -> "sender@example.invalid"); r.add("notify.smtp.starttls", () -> false);
    }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;

    @AfterAll static void closeFixtures() throws Exception {
        try { ID.server.stop(0); } finally { SMTP.close(); }
    }

    @Test void req_d_013_ownAddressReceiptCannotOverwriteLaterEditOrExposeOtherUser() {
        assertThat(call(101, HttpMethod.GET, null, null).getBody()).containsEntry("email", null);
        var first = call(101, HttpMethod.PUT, "address-first", "first@example.invalid");
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(call(102, HttpMethod.GET, null, null).getBody()).containsEntry("email", null);
        assertThat(call(101, HttpMethod.PUT, "address-next", "next@example.invalid").getStatusCode().value())
                .isEqualTo(200);
        assertThat(call(101, HttpMethod.PUT, "address-first", "first@example.invalid").getBody())
                .isEqualTo(first.getBody());
        assertThat(call(101, HttpMethod.GET, null, null).getBody()).containsEntry("email", "next@example.invalid");
        assertThat(call(101, HttpMethod.PUT, "address-first", "different@example.invalid")
                .getStatusCode().value()).isEqualTo(409);
        assertThat(call(101, HttpMethod.PUT, "address-clear", null).getBody()).containsEntry("email", null);
        assertThat(call(101, HttpMethod.GET, null, null).getBody()).containsEntry("email", null);
    }

    @Test void req_d_013_invalidAddressAndServiceAccessAreRejectedWithoutPrivateData() {
        for (String address : List.of("invalid", "a@example.invalid\r\nBCC:b@example.invalid",
                "Name <a@example.invalid>", "a@example.invalid,b@example.invalid")) {
            var rejected = call(103, HttpMethod.PUT, "invalid-" + address.hashCode(), address);
            assertThat(rejected.getStatusCode().value()).isEqualTo(400);
            assertThat(rejected.getBody().toString()).doesNotContain(address);
        }
        assertThat(call(103, HttpMethod.PUT, null, "a@example.invalid").getStatusCode().value()).isEqualTo(400);
        var headers = headers(71, "m1-seat", "service");
        assertThat(http.exchange("/api/d/notify/v1/delivery-address", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class).getStatusCode().value()).isEqualTo(403);
        ID.identityStatus.set(403);
        try {
            assertThat(call(103, HttpMethod.PUT, "revoked", "a@example.invalid").getStatusCode().value())
                    .isEqualTo(403);
        } finally { ID.identityStatus.set(200); }
    }

    @Test void req_m1_007_userIdReminderUsesOptedInAddressAndKeepsRequestReceiptPrivate() {
        SMTP.messages.clear(); SMTP.recipients.clear();
        jdbc.update("INSERT INTO notify_template(code,name,subject,body,variables) "
                + "VALUES ('ADDRESS_TEST','address','预约提醒','请准时签到','[]') ON CONFLICT (code) DO NOTHING");
        assertThat(call(104, HttpMethod.PUT, "reminder-address", "owner104@example.invalid")
                .getStatusCode().value()).isEqualTo(200);
        // 单独保存地址不代表同意使用邮件推送。
        assertThat(message("address-before-opt", 104).getBody()).containsEntry("channel", "LOG");
        assertThat(SMTP.messages).isEmpty();
        assertThat(preference(104, "address-opt", List.of("EMAIL", "LOG")).getStatusCode().value()).isEqualTo(200);
        var first = message("address-after-opt", 104);
        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(SMTP.recipients).containsExactly("RCPT TO:<owner104@example.invalid>");
        assertThat(SMTP.messages).hasSize(1);
        assertThat(first.getBody().toString()).doesNotContain("owner104@example.invalid");
        var replay = message("address-after-opt", 104);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(SMTP.messages).hasSize(1);
        assertThat(replay.getBody().toString()).doesNotContain("owner104@example.invalid");
        assertThat(preference(104, "address-disable", List.of("LOG", "EMAIL")).getStatusCode().value())
                .isEqualTo(200);
        assertThat(message("address-after-disable", 104).getBody()).containsEntry("channel", "LOG");
        assertThat(SMTP.messages).hasSize(1);
    }

    private ResponseEntity<Map> call(long user, HttpMethod method, String key, String email) {
        var body = new java.util.HashMap<String, Object>(); body.put("email", email);
        try {
            // 使用契约的显式 null，避免应用全局 NON_NULL 配置改写测试请求。
            Object wire = method == HttpMethod.GET ? null : new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(body);
            return exchange("/delivery-address", method, user, null, key, wire);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }
    private ResponseEntity<Map> preference(long user, String key, List<String> channels) {
        return exchange("/preferences", HttpMethod.PUT, user, null, key, Map.of("channels", channels));
    }
    private ResponseEntity<Map> message(String key, long user) {
        return exchange("/messages", HttpMethod.POST, 71, "m1-seat", key, Map.of(
                "bizKey", key, "templateCode", "ADDRESS_TEST", "channel", "AUTO",
                "recipients", List.of(Map.of("userId", user)), "variables", Map.of()));
    }
    private ResponseEntity<Map> exchange(String path, HttpMethod method, long user, String service,
                                         String key, Object body) {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        return http.exchange("/api/d/notify/v1" + path, method,
                new HttpEntity<>(body, headers(user, service, key)), Map.class);
    }
    private HttpHeaders headers(long user, String service, String key) {
        var headers = new HttpHeaders(); headers.setBearerAuth(ID.token(user, service));
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (service != null) headers.set("X-Caller-Service", service);
        if (key != null) headers.set("Idempotency-Key", key);
        return headers;
    }
}
