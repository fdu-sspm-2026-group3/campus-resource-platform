package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.fudan.csp.dnotify.application.ScheduledDispatcher;

/**
 * 定时投递器测试（GAP-022）。
 *
 * <p><b>为什么单独一个测试类</b>：{@code NotificationFlowTest} 已经覆盖了
 * "定时消息创建后停在 SCHEDULED"和"取消"，但<b>没有覆盖"到点真的会发出"</b>。
 * 调度器的 {@code dispatchDue()} 在没有边界时可能永不执行，四条断言全绿也说明不了
 * 提醒会发出去。本类把 {@code Clock} 换成可推进的假时钟，直接验证调度行为
 * （AGENTS.md R-21：时间必须来自注入的 Clock）。</p>
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>Testcontainers 起真实 PostgreSQL（R-18），不使用 H2</li>
 *   <li>把 {@code notify.dispatch-interval-ms} 拉长到 1 小时，使后台线程
 *       除启动瞬间外不会自动扫描；投递时机由测试显式调用 {@code dispatchDue()} 决定，
 *       断言不会因后台线程抢跑而变得不稳定</li>
 *   <li>消息通过真实 HTTP 创建，只把时钟推进作为调度触发条件，
 *       不直接操作数据库构造 SCHEDULED 行——否则测的是测试自己</li>
 * </ul>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.dispatch-interval-ms=3600000")
@Import(ScheduledDispatchTest.TimeConfig.class)
@Testcontainers
class ScheduledDispatchTest extends NotifyHttpTest {

    private static final String TEMPLATE_CODE = "SEAT_REMIND_BEFORE";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    /** 假时钟：测试可按需把"现在"向后推，模拟到点。 */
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
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfig {
        // 方法名不能与 ClockConfig#clock 同名，否则触发 BeanDefinitionOverrideException
        @Bean
        @Primary
        MovingClock scheduledDispatchClock() {
            return new MovingClock();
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
        jdbc.update("""
            INSERT INTO notify_template (code, name, subject, body, variables)
            VALUES (?, ?, ?, ?, CAST(? AS jsonb))
            ON CONFLICT (code) DO NOTHING
            """,
                TEMPLATE_CODE,
                "自习座位开始前提醒",
                "提醒：${roomName} ${timeFrom} 开始",
                "您的座位 ${seatNo} 将于 ${timeFrom} 开始使用。",
                "[\"roomName\",\"seatNo\",\"timeFrom\",\"timeTo\"]");
    }

    // --------------------------------------------------------------------------
    // REQ-D-015：到点投递
    // --------------------------------------------------------------------------

    @Test
    @DisplayName("REQ-D-015 到点后调度器把 SCHEDULED 投递为 SENT，并记录 sentAt 与尝试次数")
    void req_d_015_dueMessageIsDelivered() {
        Instant dueAt = clock.instant().plusSeconds(600);
        String bizKey = "m1:reservation:7001:remind-before";
        String messageId = createScheduled(bizKey, dueAt);

        // 未到点：扫描不应改动任何消息
        dispatcher.dispatchDue();
        assertThat(statusOf(messageId)).as("未到点不得投递").isEqualTo("SCHEDULED");

        // 推进到到期时刻之后
        clock.advanceTo(dueAt.plusSeconds(1));
        dispatcher.dispatchDue();

        Map<String, Object> row = rowOf(messageId);
        assertThat(row.get("status")).as("到点后投递成功").isEqualTo("SENT");
        assertThat(row.get("sent_at")).as("必须记录投递时刻").isNotNull();
        assertThat(((Number) row.get("attempt_count")).intValue()).as("尝试次数为 1").isEqualTo(1);
        assertThat(row.get("last_error")).as("成功时不得残留失败原因").isNull();
    }

    @Test
    @DisplayName("REQ-D-015 已投递的消息不会被重复扫描投递")
    void req_d_015_deliveredMessageIsNotRedelivered() {
        Instant dueAt = clock.instant().plusSeconds(60);
        String messageId = createScheduled("m1:reservation:7002:remind-before", dueAt);

        clock.advanceTo(dueAt.plusSeconds(1));
        dispatcher.dispatchDue();
        dispatcher.dispatchDue();

        Map<String, Object> row = rowOf(messageId);
        assertThat(row.get("status")).isEqualTo("SENT");
        assertThat(((Number) row.get("attempt_count")).intValue())
                .as("重复扫描不得重复投递，尝试次数仍为 1").isEqualTo(1);
    }

    @Test
    @DisplayName("REQ-D-015 已取消的定时通知不会被调度器发出")
    void req_d_015_cancelledMessageIsNotDelivered() {
        Instant dueAt = clock.instant().plusSeconds(60);
        String messageId = createScheduled("m1:reservation:7003:remind-before", dueAt);

        ResponseEntity<Map> cancelled = rest.exchange(
                "/api/d/notify/v1/messages/" + messageId, HttpMethod.DELETE, null, Map.class);
        assertThat(cancelled.getStatusCode()).isEqualTo(HttpStatus.OK);

        clock.advanceTo(dueAt.plusSeconds(3600));
        dispatcher.dispatchDue();

        Map<String, Object> row = rowOf(messageId);
        assertThat(row.get("status")).as("取消后即使到点也不得发出").isEqualTo("CANCELLED");
        assertThat(row.get("sent_at")).as("不得记录投递时刻").isNull();
    }

    @Test
    @DisplayName("REQ-D-017 渠道不可用时调度器置 FAILED 并记录原因，不抛异常")
    void req_d_017_unavailableChannelMarksFailed() {
        Instant dueAt = clock.instant().plusSeconds(60);
        // 直接构造一条 EMAIL 渠道的定时消息：EMAIL 尚未实现（ADR-0003），
        // 调度器取不到实现时必须降级为 FAILED，而不是让异常冒泡打断整批投递。
        String messageId = "ntf_gap022_email";
        jdbc.update("""
            INSERT INTO notify_message
                (message_id, biz_key, template_code, channel, status, recipients, variables,
                 subject_rendered, body_rendered, request_fingerprint, scheduled_at,
                 attempt_count, created_at, updated_at)
            VALUES (?, ?, ?, 'EMAIL', 'SCHEDULED', CAST(? AS jsonb), CAST(? AS jsonb),
                    's', 'b', 'fp-gap022', ?, 0, now(), now())
            """,
                messageId, "m1:reservation:7004:remind-before", TEMPLATE_CODE,
                "[{\"userId\":1024,\"email\":\"z@fudan.edu.cn\"}]",
                "{\"roomName\":\"3 号楼 201\",\"seatNo\":\"A-101-03\","
                        + "\"timeFrom\":\"14:00\",\"timeTo\":\"16:00\"}",
                java.sql.Timestamp.from(dueAt));

        clock.advanceTo(dueAt.plusSeconds(1));
        dispatcher.dispatchDue();

        Map<String, Object> row = rowOf(messageId);
        assertThat(row.get("status")).as("渠道不可用置 FAILED").isEqualTo("FAILED");
        assertThat((String) row.get("last_error")).as("必须记录不可用原因").contains("EMAIL");
    }

    // --------------------------------------------------------------------------
    // 工具
    // --------------------------------------------------------------------------

    private String createScheduled(String bizKey, Instant dueAt) {
        Map<String, Object> body = new HashMap<>(Map.of(
                "bizKey", bizKey,
                "templateCode", TEMPLATE_CODE,
                "channel", "LOG",
                "recipients", List.of(Map.of("userId", 1024, "email", "z@fudan.edu.cn")),
                "variables", Map.of(
                        "roomName", "3 号楼 201",
                        "seatNo", "A-101-03",
                        "timeFrom", "14:00",
                        "timeTo", "16:00")));
        body.put("scheduledAt", OffsetDateTime.ofInstant(dueAt, ZoneOffset.UTC).toString());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", bizKey);
        headers.set("X-Caller-Service", "m1-seat");

        ResponseEntity<Map> resp = rest.exchange("/api/d/notify/v1/messages", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resp.getBody().get("status")).isEqualTo("SCHEDULED");
        return (String) resp.getBody().get("messageId");
    }

    private String statusOf(String messageId) {
        return jdbc.queryForObject(
                "SELECT status FROM notify_message WHERE message_id = ?", String.class, messageId);
    }

    private Map<String, Object> rowOf(String messageId) {
        return jdbc.queryForMap(
                "SELECT status, sent_at, attempt_count, last_error FROM notify_message "
                        + "WHERE message_id = ?", messageId);
    }
}
