package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.fudan.csp.dnotify.application.ScheduledDispatcher;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import com.fudan.csp.dnotify.domain.NotificationChannel.DeliveryResult;
import com.fudan.csp.dnotify.domain.NotificationChannel.DeliveryTarget;

/**
 * 投递失败的重试队列（GAP-021 / REQ-D-017）。
 *
 * <p><b>这不是新功能，是补契约欠账。</b>契约在第 48、234 行与 MessageStatus
 * 的说明里三处写着 {@code FAILED} 消息「已进入重试队列」，但实现里既没有队列
 * 也没有重试：失败即永久丢弃。下游按契约理解「失败了会补发」，实际收不到。</p>
 *
 * <p>本类验证四件事：</p>
 * <ol>
 *   <li>渠道不可用时消息<b>仍然落库</b>为 FAILED——当前实现直接抛 503 不落库，
 *       调用方连"发失败了"这件事都查不到</li>
 *   <li>FAILED 消息带 {@code nextRetryAt}，表示确实在队列里</li>
 *   <li>到点重投，失败则退避到更晚的时刻，{@code attemptCount} 累计</li>
 *   <li>次数耗尽后 {@code nextRetryAt} 置空，不再自动恢复，必须人工介入</li>
 * </ol>
 *
 * <p>用可推进的假 Clock 控制退避时间（R-21），真实 PostgreSQL（R-18）。</p>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.dispatch-interval-ms=3600000")
@Import(RetryOutboxTest.TimeConfig.class)
@Testcontainers
class RetryOutboxTest extends NotifyHttpTest {

    private static final String TEMPLATE_CODE = "SEAT_REMIND_BEFORE";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static class MovingClock extends Clock {
        private final AtomicReference<Instant> time = new AtomicReference<>(Instant.now());

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return time.get();
        }

        void advanceTo(Instant target) {
            time.set(target);
        }

        void advanceSeconds(long seconds) {
            time.set(time.get().plusSeconds(seconds));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfig {
        @Bean
        @Primary
        MovingClock retryOutboxClock() {
            return new MovingClock();
        }

        /**
         * 一个「存在但必失败」的渠道夹具。
         *
         * <p>为什么需要它：其余用例用 EMAIL 走的是「渠道没有实现」分支
         * （{@code router.resolve} 返回 null），那条路径<b>不会真的调用 send</b>。
         * 而真实世界的失败大多是「渠道在，但对方拒绝了」——
         * SMTP 认证失败、微信接口 5xx。只有让 send 真的返回失败，
         * 才能验证重试逻辑本身，而不是只验证了"渠道缺失"这一种情况。</p>
         *
         * <p>变异验证暴露过这个缺口：把重试的成功判定改成恒真，
         * 6 项测试全部通过——说明它们没有真正走到失败分支。</p>
         */
        @Bean
        NotificationChannel alwaysFailingChannel() {
            return new NotificationChannel() {
                @Override
                public Channel channel() {
                    return Channel.WECHAT;
                }

                @Override
                public DeliveryResult send(DeliveryTarget target) {
                    return DeliveryResult.failure("夹具渠道固定失败");
                }
            };
        }
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MovingClock clock;

    @Autowired
    private ScheduledDispatcher dispatcher;

    @BeforeEach
    void seedTemplate() {
        clock.advanceTo(Instant.now());
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'm1:retry:%'");
        // 本类的 WECHAT 夹具要实际进入 send 失败分支；生产种子默认关闭该渠道。
        jdbc.update("UPDATE notify_channel_config SET enabled=TRUE WHERE code='WECHAT'");
        jdbc.update("""
            INSERT INTO notify_template (code, name, subject, body, variables)
            VALUES (?, ?, ?, ?, CAST(? AS jsonb))
            ON CONFLICT (code) DO NOTHING
            """,
                TEMPLATE_CODE, "自习座位开始前提醒", "提醒：${roomName} 开始",
                "您的座位 ${seatNo} 将于 ${timeFrom} 开始使用。",
                "[\"roomName\",\"seatNo\",\"timeFrom\",\"timeTo\"]");
    }

    // --------------------------------------------------------------------------
    // 契约欠账：渠道不可用必须落库，不能只抛 503
    // --------------------------------------------------------------------------

    @Test
    @DisplayName("REQ-D-017 渠道不可用时消息仍落库为 FAILED，并进入重试队列")
    void req_d_017_unavailableChannelPersistsFailedMessage() {
        String bizKey = "m1:retry:1001:remind-before";

        ResponseEntity<Map> resp = post(bizKey, "EMAIL");

        // 契约：503 + 消息已落库为 FAILED 并进入重试队列（不静默丢弃）
        assertThat(resp.getStatusCode().value()).isEqualTo(503);
        assertThat(resp.getBody().get("code")).isEqualTo("CHANNEL_UNAVAILABLE");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, next_retry_at, last_error FROM notify_message WHERE biz_key = ?",
                bizKey);
        assertThat(row.get("status")).as("失败也必须留痕，不能只返回 503").isEqualTo("FAILED");
        assertThat(row.get("next_retry_at")).as("必须进入重试队列").isNotNull();
        assertThat((String) row.get("last_error")).contains("EMAIL");
    }

    @Test
    @DisplayName("REQ-D-017 查询接口返回 nextRetryAt，调用方据此判断是否还会自动恢复")
    void req_d_017_messageExposesNextRetryAt() {
        String bizKey = "m1:retry:1002:remind-before";
        post(bizKey, "EMAIL");

        String messageId = jdbc.queryForObject(
                "SELECT message_id FROM notify_message WHERE biz_key = ?", String.class, bizKey);
        ResponseEntity<Map> detail = rest.getForEntity(
                "/api/d/notify/v1/messages/" + messageId, Map.class);

        assertThat(detail.getBody().get("status")).isEqualTo("FAILED");
        assertThat(detail.getBody().get("nextRetryAt"))
                .as("重试期间 nextRetryAt 有值 = 还会自动重投").isNotNull();
        assertThat(((Number) detail.getBody().get("attemptCount")).intValue()).isEqualTo(1);
    }

    // --------------------------------------------------------------------------
    // 退避与耗尽
    // --------------------------------------------------------------------------

    @Test
    @DisplayName("REQ-D-017 到点重投仍失败时退避到更晚的时刻，尝试次数累计")
    void req_d_017_retryBacksOffAndCountsAttempts() {
        String bizKey = "m1:retry:1003:remind-before";
        post(bizKey, "EMAIL");
        String messageId = idOf(bizKey);

        Instant firstRetry = retryAtOf(messageId);
        assertThat(firstRetry).isNotNull();

        // 未到点：扫描不得改动
        dispatcher.dispatchDue();
        assertThat(attemptsOf(messageId)).as("未到点不得重投").isEqualTo(1);

        // 到点：重投一次，仍然失败，退避到更晚
        clock.advanceTo(firstRetry.plusSeconds(1));
        dispatcher.dispatchDue();

        assertThat(attemptsOf(messageId)).as("重投一次，尝试次数累计").isEqualTo(2);
        assertThat(statusOf(messageId)).as("仍失败").isEqualTo("FAILED");
        Instant second = retryAtOf(messageId);
        assertThat(second).as("继续排队").isNotNull();
        assertThat(second).as("退避到更晚，不是原地重试").isAfter(firstRetry);
    }

    @Test
    @DisplayName("REQ-D-017 重试次数耗尽后 nextRetryAt 置空，不再自动恢复")
    void req_d_017_exhaustedRetryStopsAndRequiresAttention() {
        String bizKey = "m1:retry:1004:remind-before";
        post(bizKey, "EMAIL");
        String messageId = idOf(bizKey);

        // 反复推进时钟直到队列放弃（上限保护，避免测试无限循环）
        for (int i = 0; i < 10 && retryAtOf(messageId) != null; i++) {
            clock.advanceTo(retryAtOf(messageId).plusSeconds(1));
            dispatcher.dispatchDue();
        }

        assertThat(retryAtOf(messageId)).as("耗尽后不再排队，调用方据此判断需人工介入").isNull();
        assertThat(statusOf(messageId)).as("状态仍为 FAILED，不是被静默丢弃").isEqualTo("FAILED");
        assertThat((String) jdbc.queryForObject(
                "SELECT last_error FROM notify_message WHERE message_id = ?", String.class, messageId))
                .as("保留最后一次失败原因").isNotBlank();
        assertThat(attemptsOf(messageId)).as("尝试次数有上限，不会无限增长").isLessThanOrEqualTo(6);
    }

    @Test
    @DisplayName("REQ-D-017 已放弃的消息不再被扫描")
    void req_d_017_abandonedMessageIsNotRetried() {
        String bizKey = "m1:retry:1005:remind-before";
        post(bizKey, "EMAIL");
        String messageId = idOf(bizKey);

        for (int i = 0; i < 10 && retryAtOf(messageId) != null; i++) {
            clock.advanceTo(retryAtOf(messageId).plusSeconds(1));
            dispatcher.dispatchDue();
        }
        int exhausted = attemptsOf(messageId);

        clock.advanceSeconds(86400);
        dispatcher.dispatchDue();

        assertThat(attemptsOf(messageId)).as("放弃后不再重投").isEqualTo(exhausted);
    }

    @Test
    @DisplayName("REQ-D-017 已投递成功的消息不进入重试队列")
    void req_d_017_sentMessageNeverEntersRetryQueue() {
        String bizKey = "m1:retry:1006:remind-before";
        post(bizKey, "LOG");
        String messageId = idOf(bizKey);

        assertThat(statusOf(messageId)).isEqualTo("SENT");
        assertThat(retryAtOf(messageId)).as("成功的消息不该排队").isNull();
    }

    @Test
    @DisplayName("REQ-D-017 渠道存在但发送失败时同样进入重试队列，重投仍失败会持续退避")
    void req_d_017_sendFailureEntersRetryQueueAndKeepsBackingOff() {
        // 走 WECHAT：夹具渠道存在但 send 恒失败，覆盖"渠道在、对方拒绝"这条真实路径。
        // 其余用例用的 EMAIL 是"渠道未实现"，那条路径根本不会调用 send。
        String bizKey = "m1:retry:1007:remind-before";
        ResponseEntity<Map> resp = post(bizKey, "WECHAT");

        // 渠道存在，所以不是 503，而是 202 + status=FAILED
        assertThat(resp.getStatusCode().value()).isEqualTo(202);
        assertThat(resp.getBody().get("status")).isEqualTo("FAILED");

        String messageId = (String) resp.getBody().get("messageId");
        assertThat(retryAtOf(messageId)).as("发送失败也必须排队").isNotNull();
        assertThat((String) jdbc.queryForObject(
                "SELECT last_error FROM notify_message WHERE message_id = ?",
                String.class, messageId)).contains("固定失败");

        Instant first = retryAtOf(messageId);
        clock.advanceTo(first.plusSeconds(1));
        dispatcher.dispatchDue();

        assertThat(attemptsOf(messageId)).as("重投一次").isEqualTo(2);
        assertThat(statusOf(messageId)).as("重投仍然失败，状态保持 FAILED").isEqualTo("FAILED");
        assertThat(retryAtOf(messageId)).as("继续退避排队").isAfter(first);
    }

    // --------------------------------------------------------------------------
    // 工具
    // --------------------------------------------------------------------------

    private ResponseEntity<Map> post(String bizKey, String channel) {
        Map<String, Object> body = new HashMap<>(Map.of(
                "bizKey", bizKey,
                "templateCode", TEMPLATE_CODE,
                "channel", channel,
                "recipients", List.of(Map.of("userId", 1024, "email", "z@fudan.edu.cn",
                        "wechatOpenId", "fixture-openid")),
                "variables", Map.of(
                        "roomName", "3 号楼 201",
                        "seatNo", "A-101-03",
                        "timeFrom", "14:00",
                        "timeTo", "16:00")));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", bizKey);
        headers.set("X-Caller-Service", "m1-seat");
        return rest.exchange("/api/d/notify/v1/messages", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private String idOf(String bizKey) {
        return jdbc.queryForObject(
                "SELECT message_id FROM notify_message WHERE biz_key = ?", String.class, bizKey);
    }

    private String statusOf(String messageId) {
        return jdbc.queryForObject(
                "SELECT status FROM notify_message WHERE message_id = ?", String.class, messageId);
    }

    private int attemptsOf(String messageId) {
        return jdbc.queryForObject(
                "SELECT attempt_count FROM notify_message WHERE message_id = ?",
                Integer.class, messageId);
    }

    private Instant retryAtOf(String messageId) {
        java.sql.Timestamp ts = jdbc.queryForObject(
                "SELECT next_retry_at FROM notify_message WHERE message_id = ?",
                java.sql.Timestamp.class, messageId);
        return ts == null ? null : ts.toInstant();
    }
}
