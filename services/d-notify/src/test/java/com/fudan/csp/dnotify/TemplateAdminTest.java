package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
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
 * 模板管理与渠道查询（G3-08 / G3-09，REQ-D-014 / REQ-D-013）。
 *
 * <p>设计要点同 {@link NotificationFlowTest}：只通过 HTTP 驱动，不引用 Service / Repository，
 * 因此实现未写时先红、写完即绿。</p>
 *
 * <p>与 {@code NotificationFlowTest} 的分工：那个文件验证「发送链路」，
 * 本文件验证「模板这一份数据的增查改」以及「模板改动对发送的即时影响」。</p>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class TemplateAdminTest extends NotifyHttpTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String SEEDED = "SEAT_REMIND_BEFORE";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanCustomTemplates() {
        // 只删本测试自建的模板，种子模板保持不动（R-04：测试不得破坏种子基线）
        jdbc.update("DELETE FROM notify_template WHERE code LIKE 'TEST\\_%'");
    }

    // --------------------------------------------------------------------------
    // 查询（REQ-D-014）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-014 模板列表返回种子模板且含变量清单")
    void req_d_014_listTemplatesIncludesSeededTemplates() {
        ResponseEntity<List> resp = rest.getForEntity("/api/d/notify/v1/templates", List.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();

        Map<String, Object> seat = find(resp.getBody(), SEEDED);
        assertThat(seat).as("种子模板 %s 必须可查", SEEDED).isNotNull();
        assertThat(stringList(seat.get("variables")))
                .containsExactly("roomName", "seatNo", "timeFrom", "timeTo");
        assertThat(seat.get("enabled")).isEqualTo(true);
    }

    @Test
    @DisplayName("REQ-D-014 模板列表按 enabled 过滤")
    void req_d_014_listTemplatesFiltersByEnabled() {
        template("TEST_DISABLED_ONE", List.of("x"));
        jdbc.update("UPDATE notify_template SET enabled = FALSE WHERE code = 'TEST_DISABLED_ONE'");

        ResponseEntity<List> onlyEnabled =
                rest.getForEntity("/api/d/notify/v1/templates?enabled=true", List.class);
        ResponseEntity<List> onlyDisabled =
                rest.getForEntity("/api/d/notify/v1/templates?enabled=false", List.class);

        assertThat(onlyEnabled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(find(onlyEnabled.getBody(), "TEST_DISABLED_ONE")).isNull();

        assertThat(onlyDisabled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(find(onlyDisabled.getBody(), "TEST_DISABLED_ONE")).isNotNull();
    }

    @Test
    @DisplayName("REQ-D-014 查询单个模板：存在返回 200，不存在返回 404")
    void req_d_014_getTemplateNotFound() {
        ResponseEntity<Map> ok = rest.getForEntity(
                "/api/d/notify/v1/templates/" + SEEDED, Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody().get("code")).isEqualTo(SEEDED);

        ResponseEntity<Map> missing = rest.getForEntity(
                "/api/d/notify/v1/templates/TEST_NO_SUCH", Map.class);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getBody().get("code")).isEqualTo("TEMPLATE_NOT_FOUND");
    }

    // --------------------------------------------------------------------------
    // 新建（REQ-D-014）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-014 新建模板 → 201 且可查")
    void req_d_014_createTemplate() {
        ResponseEntity<Map> resp = create(Map.of(
                "code", "TEST_NEW_ONE",
                "name", "测试模板",
                "subject", "标题 ${name}",
                "body", "正文 ${name}",
                "variables", List.of("name")));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(resp.getBody().get("code")).isEqualTo("TEST_NEW_ONE");
        assertThat(resp.getBody().get("enabled")).isEqualTo(true);
        assertThat(stringList(resp.getBody().get("variables"))).containsExactly("name");

        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM notify_template WHERE code = 'TEST_NEW_ONE'", Integer.class);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    @DisplayName("REQ-D-014 模板码重复 → 409 CONFLICT")
    void req_d_014_createDuplicateCodeRejected() {
        template("TEST_DUP", List.of("a"));

        ResponseEntity<Map> resp = create(Map.of(
                "code", "TEST_DUP",
                "name", "重复",
                "subject", "s",
                "body", "b",
                "variables", List.of("a")));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(resp.getBody().get("code")).isEqualTo("CONFLICT");
    }

    @Test
    @DisplayName("REQ-D-014 模板码格式非法 → 400 INVALID_ARGUMENT")
    void req_d_014_invalidCodeRejected() {
        ResponseEntity<Map> resp = create(Map.of(
                "code", "lower_case",
                "name", "n",
                "subject", "s",
                "body", "b",
                "variables", List.of()));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
        assertThat(resp.getBody().get("details")).isNotNull();
    }

    @Test
    @DisplayName("REQ-D-014 正文为空 → 400")
    void req_d_014_blankBodyRejected() {
        ResponseEntity<Map> resp = create(Map.of(
                "code", "TEST_BLANK",
                "name", "n",
                "subject", "s",
                "body", "   ",
                "variables", List.of()));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(resp.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
    }

    // --------------------------------------------------------------------------
    // 修改（REQ-D-014）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-014 修改模板：变量清单变化立即影响后续发送")
    void req_d_014_updateTemplateAffectsSubsequentSendsImmediately() {
        template("TEST_UPDATE", List.of("roomName"));

        // 修改前：只要求 roomName，可以发出去
        ResponseEntity<Map> before = send("m1:reservation:8001:remind-before", "TEST_UPDATE",
                Map.of("roomName", "3 号楼 201"));
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        // 增加一个变量要求
        ResponseEntity<Map> updated = update("TEST_UPDATE", Map.of(
                "name", "改后名称",
                "subject", "新标题 ${roomName}",
                "body", "新正文 ${roomName} ${seatNo}",
                "variables", List.of("roomName", "seatNo")));

        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody().get("name")).isEqualTo("改后名称");
        assertThat(stringList(updated.getBody().get("variables")))
                .containsExactly("roomName", "seatNo");

        // 修改后：不提供 seatNo 必须被拒（证明改动即时生效，没有缓存旧定义）
        ResponseEntity<Map> after = send("m1:reservation:8002:remind-before", "TEST_UPDATE",
                Map.of("roomName", "3 号楼 201"));
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(after.getBody().get("code")).isEqualTo("TEMPLATE_VARIABLE_MISSING");
    }

    @Test
    @DisplayName("REQ-D-014 修改省略 enabled 时保持原值")
    void req_d_014_updateWithoutEnabledKeepsCurrentValue() {
        template("TEST_KEEP_ENABLED", List.of());

        ResponseEntity<Map> resp = update("TEST_KEEP_ENABLED", Map.of(
                "name", "n", "subject", "s", "body", "b", "variables", List.of()));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("enabled"))
                .as("省略 enabled 不得把模板意外停用").isEqualTo(true);
    }

    @Test
    @DisplayName("REQ-D-014 停用模板后新消息被拒绝且不落库")
    void req_d_014_disabledTemplateRejectsNewMessage() {
        template("TEST_DISABLE_SEND", List.of("a"));

        ResponseEntity<Map> disabled = update("TEST_DISABLE_SEND", Map.of(
                "name", "n", "subject", "s", "body", "b",
                "variables", List.of("a"), "enabled", false));
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(disabled.getBody().get("enabled")).isEqualTo(false);

        ResponseEntity<Map> sent = send("m1:reservation:9001:remind-before",
                "TEST_DISABLE_SEND", Map.of("a", "x"));

        assertThat(sent.getStatusCode()).as("停用模板不得继续发送").isEqualTo(HttpStatus.CONFLICT);
        assertThat(sent.getBody().get("code")).isEqualTo("TEMPLATE_DISABLED");

        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM notify_message WHERE biz_key = ?", Integer.class,
                "m1:reservation:9001:remind-before");
        assertThat(rows).as("被拒绝的消息不得落库").isZero();
    }

    @Test
    @DisplayName("REQ-D-014 重新启用模板后可以继续发送")
    void req_d_014_reenabledTemplateAcceptsMessagesAgain() {
        template("TEST_REENABLE", List.of("a"));
        update("TEST_REENABLE", Map.of("name", "n", "subject", "s", "body", "b",
                "variables", List.of("a"), "enabled", false));

        ResponseEntity<Map> disabled = send("m1:reservation:9002:remind-before",
                "TEST_REENABLE", Map.of("a", "x"));
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<Map> enabled = update("TEST_REENABLE", Map.of(
                "name", "n", "subject", "s", "body", "b",
                "variables", List.of("a"), "enabled", true));
        assertThat(enabled.getBody().get("enabled")).isEqualTo(true);

        ResponseEntity<Map> sent = send("m1:reservation:9003:remind-before",
                "TEST_REENABLE", Map.of("a", "x"));
        assertThat(sent.getStatusCode()).as("重新启用后应恢复发送").isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    @DisplayName("REQ-D-014 修改不存在的模板 → 404")
    void req_d_014_updateMissingTemplateNotFound() {
        ResponseEntity<Map> resp = update("TEST_NO_SUCH", Map.of(
                "name", "n", "subject", "s", "body", "b", "variables", List.of()));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(resp.getBody().get("code")).isEqualTo("TEMPLATE_NOT_FOUND");
    }

    @Test
    @DisplayName("REQ-D-014 修改时模板码不可变：请求体里的 code 被忽略")
    void req_d_014_updateKeepsCode() {
        template("TEST_IMMUTABLE", List.of("a"));

        Map<String, Object> body = new HashMap<>(Map.of(
                "name", "n", "subject", "s", "body", "b", "variables", List.of("a")));
        body.put("code", "TEST_HIJACKED");

        ResponseEntity<Map> resp = update("TEST_IMMUTABLE", body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("code")).isEqualTo("TEST_IMMUTABLE");
        Integer hijacked = jdbc.queryForObject(
                "SELECT count(*) FROM notify_template WHERE code = 'TEST_HIJACKED'", Integer.class);
        assertThat(hijacked).isZero();
    }

    // --------------------------------------------------------------------------
    // 渠道（REQ-D-013）
    // --------------------------------------------------------------------------
    @Test
    @DisplayName("REQ-D-013 渠道列表返回已实现渠道及其优先级")
    void req_d_013_listChannels() {
        ResponseEntity<List> resp = rest.getForEntity("/api/d/notify/v1/channels", List.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();

        Map<String, Object> log = find(resp.getBody(), "LOG");
        assertThat(log).as("LOG 渠道必须可用（G3-04 全组解阻塞的前提）").isNotNull();
        assertThat(log.get("enabled")).isEqualTo(true);
        assertThat(log.get("priority")).isNotNull();
    }

    // --------------------------------------------------------------------------
    // 工具
    // --------------------------------------------------------------------------
    /**
     * JSON 反序列化得到的是 {@code List<String>}，但静态类型是 {@code Object}。
     * 直接强转成 {@code List<?>} 会让 AssertJ 的 {@code containsExactly} 无法推断元素类型，
     * 因此在测试里做一次显式转换。
     */
    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        return value == null ? List.of() : (List<String>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> find(List<?> list, String key) {
        if (list == null) {
            return null;
        }
        for (Object o : list) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (key.equals(m.get("code")) || key.equals(m.get("channel"))) {
                return m;
            }
        }
        return null;
    }

    private void template(String code, List<String> variables) {
        jdbc.update("""
            INSERT INTO notify_template (code, name, subject, body, variables)
            VALUES (?, ?, ?, ?, CAST(? AS jsonb))
            ON CONFLICT (code) DO UPDATE SET variables = EXCLUDED.variables
            """, code, "测试模板 " + code, "标题", "正文",
                toJsonArray(variables));
    }

    private static String toJsonArray(List<String> variables) {
        return "[" + variables.stream().map(v -> "\"" + v + "\"").reduce((a, b) -> a + "," + b)
                .orElse("") + "]";
    }

    private ResponseEntity<Map> create(Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange("/api/d/notify/v1/templates", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> update(String code, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange("/api/d/notify/v1/templates/" + code, HttpMethod.PUT,
                new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> send(String bizKey, String templateCode,
                                     Map<String, String> variables) {
        Map<String, Object> body = Map.of(
                "bizKey", bizKey,
                "templateCode", templateCode,
                "channel", "LOG",
                "recipients", List.of(Map.of("userId", 1024)),
                "variables", variables);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", bizKey);
        return rest.exchange("/api/d/notify/v1/messages", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }
}
