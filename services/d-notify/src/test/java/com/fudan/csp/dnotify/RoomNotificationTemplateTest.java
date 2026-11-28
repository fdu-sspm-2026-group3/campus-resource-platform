package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class RoomNotificationTemplateTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @ParameterizedTest
    @CsvSource({"SUBMIT,PENDING_L1", "APPROVE,APPROVED", "REJECT,REJECTED", "EXPIRE,EXPIRED",
            "CANCEL,CANCELLED", "CANCEL_REJECT,APPROVED"})
    void req_d_014_m2UnifiedTemplateRendersEachActualEventAndReplaysExactlyOnce(String action, String state) {
        var headers = new HttpHeaders();
        String key = "m2-template:" + action;
        headers.set("Idempotency-Key", key);
        var body = Map.of("bizKey", key, "templateCode", "M2_WORKFLOW_EVENT", "channel", "LOG",
                "recipients", List.of(Map.of("userId", 401)),
                "variables", Map.of("bookingId", "19", "roomId", "7", "action", action, "status", state,
                    "level", "0", "timeFrom", "2026-11-26T01:00:00Z", "timeTo", "2026-11-26T02:00:00Z"));
        var first = http.postForEntity("/api/d/notify/v1/messages", new HttpEntity<>(body, headers), Map.class);
        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(first.getBody()).containsEntry("status", "SENT").containsEntry("channel", "LOG");
        assertThat((String) first.getBody().get("body")).contains("19", "7", action, state, "0",
                "2026-11-26T01:00:00Z", "2026-11-26T02:00:00Z").doesNotContain("${", "phone");
        var replay = http.postForEntity("/api/d/notify/v1/messages", new HttpEntity<>(body, headers), Map.class);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM notify_message WHERE biz_key=?",
                Integer.class, key)).isEqualTo(1);
    }
    @Test void req_d_014_m2SeedReplaysTwiceWithoutOverwritingAdminEdits() {
        var seed = new ClassPathResource("db/migration/R__seed_room_notification_templates.sql");
        assertThat(seed.exists()).isTrue();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("UPDATE notify_template SET body='自定义正文',enabled=false WHERE code='M2_WORKFLOW_EVENT'");
            var edited = jdbc.queryForList("SELECT * FROM notify_template WHERE code='M2_WORKFLOW_EVENT'");
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                ScriptUtils.executeSqlScript(connection, seed);
                ScriptUtils.executeSqlScript(connection, seed);
                return null;
            });
            assertThat(jdbc.queryForList("SELECT * FROM notify_template WHERE code='M2_WORKFLOW_EVENT'")).isEqualTo(edited);
            assertThat(edited).hasSize(1);
            status.setRollbackOnly();
        });
    }
    @ParameterizedTest @CsvSource({"BEFORE", "GRACE"})
    void req_d_014_seatDeadlineTemplateRendersSavedAbsoluteDeadline(String kind) {
        String key = "seat-deadline:" + kind;
        var headers = new HttpHeaders(); headers.set("Idempotency-Key", key);
        var body = Map.of("bizKey", key, "templateCode", "SEAT_REMIND_" + kind + "_DEADLINE",
                "channel", "LOG", "recipients", List.of(Map.of("userId", 401)),
                "variables", Map.of("roomName", "测试教室", "seatNo", "A01", "timeFrom", "今天14:00",
                        "timeTo", "今天15:00", "checkinDeadline", "2026-11-27 14:20"));
        var result = http.postForEntity("/api/d/notify/v1/messages", new HttpEntity<>(body, headers), Map.class);
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        assertThat((String) result.getBody().get("body")).contains("2026-11-27 14:20", "签到")
                .doesNotContain("10 分钟", "${");
    }
    @Test void req_d_014_newDeadlineSeedKeepsOldTemplatesAndAdminEdits() {
        var seed = new ClassPathResource("db/migration/R__seed_seat_deadline_templates.sql");
        assertThat(seed.exists()).isTrue();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            var old = jdbc.queryForList("SELECT * FROM notify_template WHERE code='SEAT_REMIND_GRACE'");
            jdbc.update("UPDATE notify_template SET body='自定义截止说明',enabled=false WHERE code='SEAT_REMIND_GRACE_DEADLINE'");
            var edited = jdbc.queryForList("SELECT * FROM notify_template WHERE code='SEAT_REMIND_GRACE_DEADLINE'");
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                ScriptUtils.executeSqlScript(connection, seed); ScriptUtils.executeSqlScript(connection, seed); return null;
            });
            assertThat(jdbc.queryForList("SELECT * FROM notify_template WHERE code='SEAT_REMIND_GRACE'")).isEqualTo(old);
            assertThat(jdbc.queryForList("SELECT * FROM notify_template WHERE code='SEAT_REMIND_GRACE_DEADLINE'")).isEqualTo(edited);
            status.setRollbackOnly();
        });
    }
}
