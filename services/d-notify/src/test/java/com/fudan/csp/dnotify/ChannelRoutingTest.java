package com.fudan.csp.dnotify;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import java.util.List;
import java.util.Map;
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
@Import(ChannelRoutingTest.Infrastructure.class)
@Testcontainers
class ChannelRoutingTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired EmailFixture email;

    static class EmailFixture implements NotificationChannel {
        final AtomicInteger deliveries = new AtomicInteger();
        @Override public Channel channel() { return Channel.EMAIL; }
        @Override public DeliveryResult send(DeliveryTarget target) {
            deliveries.incrementAndGet();
            return DeliveryResult.ok();
        }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean EmailFixture emailFixture() { return new EmailFixture(); }
    }
    @BeforeEach void prepare() {
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'p6:routing:%'");
        jdbc.update("UPDATE notify_channel_config SET enabled=TRUE, priority=20 WHERE code='EMAIL'");
        jdbc.update("UPDATE notify_channel_config SET enabled=TRUE, priority=10 WHERE code='LOG'");
        jdbc.update("UPDATE notify_channel_config SET enabled=FALSE WHERE code='WECHAT'");
        jdbc.update("""
                INSERT INTO notify_template(code,name,subject,body,variables)
                VALUES ('P6_ROUTING','fixture','subject','body','[]'::jsonb)
                ON CONFLICT (code) DO NOTHING
                """);
        email.deliveries.set(0);
    }

    @Test void req_d_013_explicitDisabledChannelIsQueuedWithoutDelivery() {
        jdbc.update("UPDATE notify_channel_config SET enabled=FALSE WHERE code='EMAIL'");
        assertThat(channelInfo("EMAIL")).containsEntry("enabled", false);
        var response = post("disabled", "EMAIL");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsEntry("code", "CHANNEL_UNAVAILABLE");
        assertThat(email.deliveries.get()).isZero();
        assertThat(jdbc.queryForMap("SELECT status,next_retry_at FROM notify_message WHERE biz_key=?",
                "p6:routing:disabled")).containsEntry("status", "FAILED").doesNotContainValue(null);
    }
    @Test void req_d_013_autoUsesConfiguredPriorityOfImplementedChannels() {
        jdbc.update("UPDATE notify_channel_config SET priority=5 WHERE code='EMAIL'");
        assertThat(channelInfo("EMAIL")).containsEntry("priority", 5).containsEntry("enabled", true);
        var response = post("priority", "AUTO");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).containsEntry("channel", "EMAIL").containsEntry("status", "SENT");
        assertThat(email.deliveries.get()).isEqualTo(1);
    }
    @Test void req_d_013_autoDoesNotSendWhenAllImplementedChannelsDisabled() {
        jdbc.update("UPDATE notify_channel_config SET enabled=FALSE");
        var response = post("none", "AUTO");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(email.deliveries.get()).isZero();
        assertThat(channelInfo("LOG")).containsEntry("enabled", false);
    }
    @Test void req_d_013_configurationChangesAffectNextCreation() {
        jdbc.update("UPDATE notify_channel_config SET enabled=FALSE WHERE code='LOG'");
        assertThat(post("before", "AUTO").getBody()).containsEntry("channel", "EMAIL");
        jdbc.update("UPDATE notify_channel_config SET enabled=TRUE WHERE code='LOG'");
        assertThat(post("after", "AUTO").getBody()).containsEntry("channel", "LOG");
        assertThat(email.deliveries.get()).isEqualTo(1);
    }
    @Test void req_d_013_autoSkipsUnimplementedChannelEvenWithHighestPriority() {
        jdbc.update("UPDATE notify_channel_config SET enabled=TRUE, priority=1 WHERE code='WECHAT'");
        assertThat(channelInfo("WECHAT")).containsEntry("priority", 1).containsEntry("enabled", false);
        var response = post("unimplemented", "AUTO");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).containsEntry("channel", "LOG").containsEntry("status", "SENT");
        assertThat(email.deliveries.get()).isZero();
    }
    @Test void req_d_013_autoFallsBackFromDisabledHighestPriorityChannel() {
        jdbc.update("UPDATE notify_channel_config SET enabled=FALSE, priority=1 WHERE code='EMAIL'");
        assertThat(channelInfo("EMAIL")).containsEntry("priority", 1).containsEntry("enabled", false);
        var response = post("fallback-disabled", "AUTO");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).containsEntry("channel", "LOG").containsEntry("status", "SENT");
        assertThat(email.deliveries.get()).isZero();
    }
    @Test void req_d_013_equalPrioritiesChooseSameChannelForSuccessiveRequests() {
        jdbc.update("UPDATE notify_channel_config SET priority=10 WHERE code='EMAIL'");
        assertThat(channelInfo("EMAIL")).containsEntry("priority", 10);
        assertThat(channelInfo("LOG")).containsEntry("priority", 10);
        for (String suffix : List.of("tie-first", "tie-second")) {
            var response = post(suffix, "AUTO");
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(response.getBody()).containsEntry("channel", "EMAIL").containsEntry("status", "SENT");
        }
        assertThat(email.deliveries.get()).isEqualTo(2);
    }
    @Test void req_d_013_implementedChannelWithoutConfigIsLastAvailableFallback() {
        jdbc.update("DELETE FROM notify_channel_config WHERE code='EMAIL'");
        try {
            assertThat(channelInfo("EMAIL")).containsEntry("enabled", true);
            assertThat((Integer) channelInfo("EMAIL").get("priority")).isGreaterThan(30);
            var preferred = post("missing-row-preferred", "AUTO");
            assertThat(preferred.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(preferred.getBody()).containsEntry("channel", "LOG");
            assertThat(email.deliveries.get()).isZero();
            jdbc.update("UPDATE notify_channel_config SET enabled=FALSE WHERE code='LOG'");
            var fallback = post("missing-row-fallback", "AUTO");
            assertThat(fallback.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(fallback.getBody()).containsEntry("channel", "EMAIL").containsEntry("status", "SENT");
            assertThat(email.deliveries.get()).isEqualTo(1);
        } finally {
            // 恢复本测试夹具的配置行，避免影响随后用例的 UPDATE 初始化。
            jdbc.update("""
                    INSERT INTO notify_channel_config(code,enabled,priority,config)
                    VALUES ('EMAIL',TRUE,20,'{}'::jsonb) ON CONFLICT (code) DO NOTHING
                    """);
        }
    }
    private Map channelInfo(String name) {
        List<Map> channels = http.getForObject("/api/d/notify/v1/channels", List.class);
        return channels.stream().filter(c -> name.equals(c.get("channel"))).findFirst().orElseThrow();
    }
    private ResponseEntity<Map> post(String suffix, String channel) {
        String key = "p6:routing:" + suffix;
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        var body = Map.of("bizKey", key, "templateCode", "P6_ROUTING", "channel", channel,
                "recipients", List.of(Map.of("userId", 17, "email", "fixture@example.invalid")),
                "variables", Map.of());
        return http.postForEntity("/api/d/notify/v1/messages", new HttpEntity<>(body, headers), Map.class);
    }
}
