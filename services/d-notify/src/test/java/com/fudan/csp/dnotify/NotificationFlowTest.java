package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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

/**
 * 通知发送链路测试（G3-03 起）。
 *
 * <p>设计要点：本测试**只通过 HTTP 接口**驱动，不直接引用 Service / Repository，
 * 因此可以在实现代码尚未编写时先编译通过、运行时因接口不存在而失败（A-RED）。</p>
 *
 * <p>硬性约定：</p>
 * <ul>
 *   <li>Testcontainers 起真实 PostgreSQL，禁止 H2（AGENTS.md R-18）</li>
 *   <li>测试方法名含需求编号 <code>req_d_nnn_*</code>（AGENTS.md R-19）</li>
 *   <li>模板通过 JDBC 直接插入，使本测试不依赖模板管理接口（G3-08/09）</li>
 * </ul>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class NotificationFlowTest extends NotifyHttpTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String TEMPLATE_CODE = "SEAT_REMIND_BEFORE";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seedTemplate() {
        jdbc.update("""
            INSERT INTO notify_template (code, name, subject, body, variables)
            VALUES (?, ?, ?, ?, CAST(? AS jsonb))
            ON CONFLICT (code) DO NOTHING
            """,
            TEMPLATE_CODE,
            "自习座位开始前提醒",
            "提醒：${roomName} ${timeFrom} 开始",
            "您的座位 ${seatNo} 将于 ${timeFrom} 开始使用，请在 ${timeTo} 前完成使用。",
            "[\"roomName\",\"seatNo\",\"timeFrom\",\"timeTo\"]");
    }

    // --------------------------------------------------------------------------
    // G3-03 / G3-04：LOG 渠道立即发送（REQ-D-012）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-012 LOG 渠道立即发送：202 且 status=SENT")
    void req_d_012_logChannelSendsMessageImmediately() {
        String bizKey = "m1:reservation:1001:remind-before";

        Map<String, Object> body = requestFor(bizKey, "A-101-03");

        ResponseEntity<Map> resp = post(body, bizKey);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().get("status")).isEqualTo("SENT");
        assertThat(resp.getBody().get("channel")).isEqualTo("LOG");
        assertThat((String) resp.getBody().get("messageId")).startsWith("ntf_");
        assertThat((String) resp.getBody().get("body"))
                .contains("A-101-03")
                .doesNotContain("${");
    }

    // --------------------------------------------------------------------------
    // G3-05 / G3-06：业务幂等（REQ-D-012）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-012 同一 bizKey 重复提交只发送一次")
    void req_d_012_sameBizKeySendsOnlyOnce() {
        String bizKey = "m1:reservation:2002:remind-before";
        Map<String, Object> body = requestFor(bizKey, "A-101-03");

        ResponseEntity<Map> first = post(body, bizKey);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        ResponseEntity<Map> second = post(body, bizKey);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().get("messageId"))
                .isEqualTo(first.getBody().get("messageId"));

        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM notify_message WHERE biz_key = ?", Integer.class, bizKey);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    @DisplayName("REQ-D-012 同一 bizKey 但请求体不同 → 409")
    void req_d_012_sameBizKeyDifferentBodyRejected() {
        String bizKey = "m1:reservation:2003:remind-before";

        assertThat(post(requestFor(bizKey, "A-101-03"), bizKey).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);

        ResponseEntity<Map> conflict = post(requestFor(bizKey, "B-202-07"), bizKey);

        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody().get("code"))
                .isEqualTo("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
    }

    // --------------------------------------------------------------------------
    // G3-08 / G3-09：模板变量校验（REQ-D-014）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-014 模板变量缺失 → 400 且不发送半成品")
    void req_d_014_missingTemplateVariableRejected() {
        String bizKey = "m1:reservation:3003:remind-before";

        Map<String, Object> body = Map.of(
                "bizKey", bizKey,
                "templateCode", TEMPLATE_CODE,
                "channel", "LOG",
                "recipients", List.of(Map.of("userId", 1024, "email", "z@fudan.edu.cn")),
                // 模板要求 roomName / seatNo / timeFrom / timeTo，这里只给 roomName
                "variables", Map.of("roomName", "3 号楼 201"));

        ResponseEntity<Map> resp = post(body, bizKey);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody().get("code")).isEqualTo("TEMPLATE_VARIABLE_MISSING");

        @SuppressWarnings("unchecked")
        Map<String, Object> details = (Map<String, Object>) resp.getBody().get("details");
        assertThat(details).containsKey("missing");
        assertThat((List<String>) details.get("missing"))
                .containsExactlyInAnyOrder("seatNo", "timeFrom", "timeTo");

        // 不得落库（不发半成品消息）
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM notify_message WHERE biz_key = ?", Integer.class, bizKey);
        assertThat(rows).isZero();
    }

    // --------------------------------------------------------------------------
    // G3-10 / G3-11：定时发送与取消（REQ-D-015）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-015 未来时间点创建 → SCHEDULED 且未发送")
    void req_d_015_scheduledMessageStaysScheduled() {
        String bizKey = "m1:reservation:4004:remind-before";
        Map<String, Object> body = requestFor(bizKey, "A-101-03",
                OffsetDateTime.now().plusHours(1));

        ResponseEntity<Map> resp = post(body, bizKey);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resp.getBody().get("status")).isEqualTo("SCHEDULED");
        assertThat(resp.getBody().get("sentAt")).isNull();
        assertThat(resp.getBody().get("scheduledAt")).isNotNull();
    }

    @Test
    @DisplayName("REQ-D-015 取消未发送的定时通知 → CANCELLED")
    void req_d_015_cancelScheduledMessage() {
        String bizKey = "m1:reservation:5005:remind-before";
        ResponseEntity<Map> created = post(
                requestFor(bizKey, "A-101-03", OffsetDateTime.now().plusHours(1)), bizKey);
        String messageId = (String) created.getBody().get("messageId");

        ResponseEntity<Map> resp = delete(messageId);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("status")).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("REQ-D-015 已发送的通知不可取消 → 409")
    void req_d_015_cannotCancelSentMessage() {
        String bizKey = "m1:reservation:6006:remind-before";
        ResponseEntity<Map> created = post(requestFor(bizKey, "A-101-03"), bizKey);
        assertThat(created.getBody().get("status")).isEqualTo("SENT");
        String messageId = (String) created.getBody().get("messageId");

        ResponseEntity<Map> resp = delete(messageId);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("REQ-X-013 未匹配的路由返回 404 而非 500")
    void req_x_013_unknownRouteReturns404() {
        // 契约冒烟会探测契约登记但实现未跟进的接口。若这类请求被全局异常处理器
        // 兜底成 500，调用方与冒烟脚本都会把「接口不存在」误判为「服务内部错误」。
        ResponseEntity<Map> resp = rest.getForEntity(
                "/api/d/notify/v1/no-such-endpoint", Map.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(resp.getBody().get("code")).isEqualTo("RESOURCE_NOT_FOUND");
    }

    // --------------------------------------------------------------------------
    // 工具
    // --------------------------------------------------------------------------
    private static Map<String, Object> requestFor(String bizKey, String seatNo) {
        return requestFor(bizKey, seatNo, null);
    }

    private static Map<String, Object> requestFor(String bizKey, String seatNo,
                                                  OffsetDateTime scheduledAt) {
        Map<String, Object> base = new java.util.HashMap<>(Map.of(
                "bizKey", bizKey,
                "templateCode", TEMPLATE_CODE,
                "channel", "LOG",
                "recipients", List.of(Map.of("userId", 1024, "email", "z@fudan.edu.cn")),
                "variables", Map.of(
                        "roomName", "3 号楼 201",
                        "seatNo", seatNo,
                        "timeFrom", "14:00",
                        "timeTo", "16:00")));
        if (scheduledAt != null) {
            base.put("scheduledAt", scheduledAt.toString());
        }
        return base;
    }

    private ResponseEntity<Map> delete(String messageId) {
        return rest.exchange("/api/d/notify/v1/messages/" + messageId,
                HttpMethod.DELETE, null, Map.class);
    }

    private ResponseEntity<Map> post(Map<String, Object> body, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        headers.set("X-Caller-Service", "m1-seat");
        return rest.exchange("/api/d/notify/v1/messages", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }
}
