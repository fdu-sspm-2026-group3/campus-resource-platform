package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.dispatch-interval-ms=3600000")
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers
class TicketNotificationTemplateTest extends NotifyHttpTest {
    private static final String API = "/api/d/notify/v1";
    private static final String ASSIGNED = "TICKET_ASSIGNED";
    private static final String RESULT = "TICKET_ACCEPTANCE_RESULT";
    private static final String TICKET = "P6-TEST-001";

    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach
    void cleanMessages() {
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'p6:tpl:%'");
    }

    @ParameterizedTest
    @ValueSource(strings = {ASSIGNED, RESULT})
    void req_d_014_ticketTemplatesAreSeededAndQueryable(String code) {
        var response = http.getForEntity(API + "/templates/" + code, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("code", code).containsEntry("enabled", true);
        var required = code.equals(ASSIGNED) ? List.of("ticketNo", "room", "category")
                : List.of("ticketNo", "result", "reason");
        assertThat((List<?>) response.getBody().get("variables")).isEqualTo(required);
        String body = (String) response.getBody().get("body");
        required.forEach(variable -> assertThat(body).contains("${" + variable + "}"));
    }

    @Test
    void req_d_012_assignedTemplateRendersForSuppliedRepairerAndReplays(CapturedOutput output) {
        var body = sendAndReplay("assigned", ASSIGNED, assignmentVariables(), 606, output);
        assertThat((String) body.get("body"))
                .contains(TICKET, "三号楼201", "照明", "派单给您").doesNotContain("${");
    }

    @ParameterizedTest
    @CsvSource({"accepted,验收通过,无", "returned,退回维修,维修后仍有异响"})
    void req_d_012_resultTemplateRendersForSuppliedReporterWithoutRating(
            String suffix, String result, String reason, CapturedOutput output) {
        var variables = Map.of("ticketNo", TICKET, "result", result, "reason", reason);
        var body = sendAndReplay(suffix, RESULT, variables, 707, output);
        assertThat((String) body.get("body"))
                .contains(TICKET, result, reason).doesNotContain("${", "星");
    }

    @ParameterizedTest
    @CsvSource({
        "TICKET_ASSIGNED,ticketNo", "TICKET_ASSIGNED,room", "TICKET_ASSIGNED,category",
        "TICKET_ACCEPTANCE_RESULT,ticketNo", "TICKET_ACCEPTANCE_RESULT,result",
        "TICKET_ACCEPTANCE_RESULT,reason"
    })
    void req_d_014_missingTicketVariableRejectsBeforePersistingOrDelivering(
            String code, String missing, CapturedOutput output) {
        var variables = new HashMap<>(code.equals(ASSIGNED) ? assignmentVariables()
                : Map.of("ticketNo", TICKET, "result", "验收通过", "reason", "无"));
        variables.remove(missing);
        var response = post("missing-" + missing, code, variables, 606);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("code", "TEMPLATE_VARIABLE_MISSING");
        var details = (Map<?, ?>) response.getBody().get("details");
        assertThat(details.get("missing")).isEqualTo(List.of(missing));
        assertThat(messageCount()).isZero();
        assertThat(output.getOut()).doesNotContain("[NOTIFY][LOG]");
    }

    @Test
    void req_d_014_legacyAcceptedTemplateKeepsRatingVariables(CapturedOutput output) {
        var template = http.getForEntity(API + "/templates/TICKET_ACCEPTED", Map.class);
        assertThat(template.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(template.getBody().get("variables")).isEqualTo(List.of("ticketNo", "rating"));
        var body = sendAndReplay("legacy", "TICKET_ACCEPTED",
                Map.of("ticketNo", TICKET, "rating", "4"), 707, output);
        assertThat((String) body.get("body")).contains(TICKET, "4 星");
    }

    @Test
    void req_d_014_repeatableTicketSeedPreservesAdminEditsAndDisabledState() {
        var seed = new ClassPathResource("db/migration/R__seed_ticket_notification_templates.sql");
        assertThat(seed.exists()).as("新增种子必须存在，供 Flyway 从空库加载").isTrue();
        assertThat(ticketTemplates()).hasSize(2);
        // 编辑和重复种子均在真实 PG 事务中验证，回滚避免改变其他用例的种子基线。
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("""
                    UPDATE notify_template
                    SET name='管理员自定义', subject='编辑标题 ${ticketNo}', body='编辑正文 ${note}',
                        variables='["ticketNo","note"]'::jsonb, enabled=FALSE
                    WHERE code IN ('TICKET_ASSIGNED','TICKET_ACCEPTANCE_RESULT')
                    """);
            var edited = ticketTemplates();
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                ScriptUtils.executeSqlScript(connection, seed);
                ScriptUtils.executeSqlScript(connection, seed);
                return null;
            });
            assertThat(ticketTemplates()).isEqualTo(edited);
            status.setRollbackOnly();
        });
    }

    private Map<?, ?> sendAndReplay(String suffix, String code, Map<String, String> variables,
                                    int recipient, CapturedOutput output) {
        var created = post(suffix, code, variables, recipient);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(created.getBody()).containsEntry("status", "SENT").containsEntry("channel", "LOG");
        assertThat((String) created.getBody().get("subject")).contains(TICKET);
        var recipients = (List<?>) created.getBody().get("recipients");
        assertThat(recipients).hasSize(1);
        assertThat(((Map<?, ?>) recipients.get(0)).get("userId")).isEqualTo(recipient);
        var replay = post(suffix, code, variables, recipient);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(created.getBody());
        assertThat(messageCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT attempt_count FROM notify_message WHERE biz_key=?", Integer.class,
                "p6:tpl:" + suffix)).isEqualTo(1);
        assertThat(output.getOut().lines().filter(line -> line.contains("[NOTIFY][LOG]")).count())
                .as("同键重放不能触发第二次真实 LOG 投递").isEqualTo(1);
        return created.getBody();
    }

    private ResponseEntity<Map> post(String suffix, String code, Map<String, String> variables,
                                     int recipient) {
        String key = "p6:tpl:" + suffix;
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        headers.set("X-Caller-Service", "m3-ticket");
        var body = Map.of("bizKey", key, "templateCode", code, "channel", "LOG",
                "recipients", List.of(Map.of("userId", recipient)), "variables", variables);
        return http.postForEntity(API + "/messages", new HttpEntity<>(body, headers), Map.class);
    }

    private int messageCount() {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notify_message WHERE biz_key LIKE 'p6:tpl:%'", Integer.class);
    }

    private List<Map<String, Object>> ticketTemplates() {
        return jdbc.queryForList("""
                SELECT * FROM notify_template
                WHERE code IN ('TICKET_ASSIGNED','TICKET_ACCEPTANCE_RESULT') ORDER BY code
                """);
    }

    private Map<String, String> assignmentVariables() {
        return Map.of("ticketNo", TICKET, "room", "三号楼201", "category", "照明");
    }
}
