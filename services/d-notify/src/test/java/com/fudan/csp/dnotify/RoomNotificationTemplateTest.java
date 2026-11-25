package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    @ValueSource(strings = {"ROOM_BOOKING_SUBMITTED", "ROOM_BOOKING_APPROVED", "ROOM_BOOKING_REJECTED",
            "ROOM_BOOKING_EXPIRED", "ROOM_BOOKING_CANCELLED", "M2_WORKFLOW_EVENT"})
    void req_d_014_m2TemplatesRenderIdOnlyRecipientsAndReplayExactlyOnce(String code) {
        var headers = new HttpHeaders();
        String key = "m2-template:" + code;
        headers.set("Idempotency-Key", key);
        var body = Map.of("bizKey", key, "templateCode", code, "channel", "LOG",
                "recipients", List.of(Map.of("userId", 401)),
                "variables", Map.of("bookingId", "19", "roomId", "7", "status", "APPROVED", "level", "0"));
        var first = http.postForEntity("/api/d/notify/v1/messages", new HttpEntity<>(body, headers), Map.class);
        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(first.getBody()).containsEntry("status", "SENT").containsEntry("channel", "LOG");
        assertThat((String) first.getBody().get("body")).contains("19", "7", "APPROVED", "0").doesNotContain("${", "phone");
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
            jdbc.update("UPDATE notify_template SET body='自定义正文',enabled=false WHERE code='ROOM_BOOKING_APPROVED'");
            var edited = jdbc.queryForList("SELECT * FROM notify_template WHERE code LIKE 'ROOM_BOOKING_%' OR code='M2_WORKFLOW_EVENT' ORDER BY code");
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                ScriptUtils.executeSqlScript(connection, seed);
                ScriptUtils.executeSqlScript(connection, seed);
                return null;
            });
            assertThat(jdbc.queryForList("SELECT * FROM notify_template WHERE code LIKE 'ROOM_BOOKING_%' OR code='M2_WORKFLOW_EVENT' ORDER BY code")).isEqualTo(edited);
            assertThat(edited).hasSize(6);
            status.setRollbackOnly();
        });
    }
}
