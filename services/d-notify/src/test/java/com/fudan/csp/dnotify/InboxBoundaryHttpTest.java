package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class InboxBoundaryHttpTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { ID.properties(r); }
    @AfterAll static void close() { ID.server.stop(0); }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void reset() {
        jdbc.update("DELETE FROM notify_message_read WHERE message_id IN"
                + " (SELECT message_id FROM notify_message WHERE biz_key LIKE 'boundary:%')");
        jdbc.update("DELETE FROM notify_message WHERE biz_key LIKE 'boundary:%'");
    }

    @Test void req_d_013_inboxAcceptsBothLegalPageSizesAndRejectsOutsideBounds() {
        insert("boundary-one", 0);
        for (int size : new int[]{1, 100}) {
            var response = call(HttpMethod.GET, "?size=" + size, null);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).containsEntry("total", 1).containsEntry("size", size);
            assertThat((List<?>) response.getBody().get("items")).hasSize(1);
        }
        for (String query : new String[]{"?size=0", "?size=101", "?page=-1"}) {
            var response = call(HttpMethod.GET, query, null);
            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(response.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
        }
    }
    @Test void req_d_013_secondPageUsesSizeOffsetAndLargePageCannotWrap() {
        for (int index = 0; index < 4; index++) insert("boundary-" + index, index);
        var response = call(HttpMethod.GET, "?page=1&size=2", null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("total", 4).containsEntry("unreadCount", 4);
        List<Map> items = (List<Map>) response.getBody().get("items");
        assertThat(items.stream().map(row -> row.get("messageId")).toList())
                .containsExactly("boundary-1", "boundary-0");
        var distant = call(HttpMethod.GET, "?page=2147483647&size=100", null);
        assertThat(distant.getStatusCode().value()).isEqualTo(200);
        assertThat((List<?>) distant.getBody().get("items")).isEmpty();
        assertThat(distant.getBody().get("total")).isEqualTo(4);
    }
    @Test void req_d_013_readAccepts64CharacterIdAndRejects65WithoutSideEffects() {
        String id = "a".repeat(64);
        insert(id, 0);
        var accepted = call(HttpMethod.PUT, "/" + id + "/read", null);
        assertThat(accepted.getStatusCode().value()).isEqualTo(200);
        assertThat(accepted.getBody().get("messageId")).isEqualTo(id);
        var rejected = call(HttpMethod.PUT, "/" + id + "a/read", null);
        assertThat(rejected.getStatusCode().value()).isEqualTo(400);
        assertThat(rejected.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message_read WHERE user_id=101",
                Integer.class)).isOne();
    }
    private void insert(String id, int second) {
        var time = Timestamp.from(Instant.parse("2026-11-25T02:00:00Z").plusSeconds(second));
        jdbc.update("""
                INSERT INTO notify_message(message_id,biz_key,template_code,channel,status,recipients,
                    variables,subject_rendered,body_rendered,request_fingerprint,created_at,updated_at)
                VALUES (?,?,'BOUNDARY','LOG','SENT','[{"userId":101}]'::jsonb,'{}'::jsonb,
                    'subject','body','boundary',?,?)
                """, id, "boundary:" + id, time, time);
    }
    private ResponseEntity<Map> call(HttpMethod method, String path, Object body) {
        var headers = new HttpHeaders(); headers.setBearerAuth(ID.token(101, null));
        return http.exchange("/api/d/notify/v1/inbox" + path, method, new HttpEntity<>(body, headers), Map.class);
    }
}
