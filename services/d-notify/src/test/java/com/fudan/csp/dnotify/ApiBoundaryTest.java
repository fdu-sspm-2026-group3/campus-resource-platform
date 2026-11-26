package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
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

/** P6-A：真实 HTTP 与 PostgreSQL 验证参数拒绝发生在受理之前。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class ApiBoundaryTest extends NotifyHttpTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired BuildProperties build;

    @BeforeEach
    void seedTemplate() {
        jdbc.update("""
                INSERT INTO notify_template (code, name, subject, body, variables)
                VALUES ('API_BOUNDARY', '边界验证', '测试', '正文', '[]'::jsonb)
                ON CONFLICT (code) DO NOTHING
                """);
    }

    @Test
    void req_x_013_responseHeadersAndErrorShareRequestTrace() {
        String trace = UUID.randomUUID().toString();
        HttpHeaders headers = headers(trace);
        ResponseEntity<Map> list = rest.exchange("/api/d/notify/v1/messages?size=100", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list.getHeaders().getFirst("X-Request-Id")).isEqualTo(trace);
        assertThat(list.getHeaders().getFirst("X-Service-Version")).isEqualTo("d-notify/" + build.getVersion());
        ResponseEntity<Map> error = rest.exchange("/api/d/notify/v1/no-such-route", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(error.getBody().get("traceId")).isEqualTo(trace);
        assertThat(error.getHeaders().getFirst("X-Request-Id")).isEqualTo(trace);
        assertThat(error.getHeaders().getFirst("X-Service-Version")).isEqualTo("d-notify/" + build.getVersion());
    }

    @Test
    void req_x_013_missingOrInvalidTraceGeneratesUuid() {
        for (String supplied : List.of("", "not-a-uuid", "1-1-1-1-1")) {
            ResponseEntity<Map> response = rest.exchange("/api/d/notify/v1/no-such-route",
                    HttpMethod.GET, new HttpEntity<>(headers(supplied)), Map.class);
            String trace = response.getHeaders().getFirst("X-Request-Id");
            assertThat(trace).matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
            assertThat(response.getBody().get("traceId")).isEqualTo(trace);
        }
        ResponseEntity<Map> missing = rest.getForEntity("/api/d/notify/v1/no-such-route", Map.class);
        assertThat(missing.getHeaders().getFirst("X-Request-Id")).isNotBlank();
        assertThat(missing.getBody().get("traceId")).isEqualTo(missing.getHeaders().getFirst("X-Request-Id"));
    }

    @Test
    void req_d_012_malformedJsonReturnsSafeBadRequest() {
        ResponseEntity<Map> response = post("{\"private-note\":\"DO_NOT_ECHO\",", "api:malformed");
        assertBadRequest(response);
        assertThat(response.getBody().toString()).doesNotContain("DO_NOT_ECHO", "java.", "com.fudan");
        assertNoMessage("api:malformed");
    }

    @Test
    void req_d_012_unknownBodyEnumIsRejectedBeforeDelivery() {
        Map<String, Object> body = request("api:bad-channel");
        body.put("channel", "INVALID_CHANNEL");
        assertBadRequest(post(body, "api:bad-channel"));
        assertNoMessage("api:bad-channel");
    }

    @Test
    void req_d_012_nestedRecipientsAreValidatedBeforeDelivery() {
        List<String> recipients = List.of("[{}]", "[{\"userId\":null}]", "[null]",
                "[{\"userId\":17,\"email\":\"invalid-address\"}]");
        for (int i = 0; i < recipients.size(); i++) {
            String key = "api:bad-recipient:" + i;
            String body = """
                    {"bizKey":"%s","templateCode":"API_BOUNDARY","channel":"LOG",
                     "recipients":%s,"variables":{}}
                    """.formatted(key, recipients.get(i));
            assertBadRequest(post(body, key));
            assertNoMessage(key);
        }
    }

    @Test
    void req_d_012_explicitChannelRequiresItsRecipientAddress() {
        for (String channel : List.of("EMAIL", "WECHAT")) {
            String key = "api:missing-address:" + channel;
            Map<String, Object> body = request(key);
            body.put("channel", channel);
            assertBadRequest(post(body, key));
            assertNoMessage(key);
        }
    }

    @Test
    void req_d_016_invalidPagingIsRejected() {
        for (String query : List.of("page=-1", "size=0", "size=101")) {
            assertBadRequest(rest.getForEntity("/api/d/notify/v1/messages?" + query, Map.class));
        }
        ResponseEntity<Map> boundary = rest.getForEntity("/api/d/notify/v1/messages?page=0&size=100", Map.class);
        assertThat(boundary.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(boundary.getBody().get("size")).isEqualTo(100);
    }

    @Test
    void req_d_016_invalidQueryEnumsAndTypesAreRejected() {
        for (String query : List.of("status=UNKNOWN", "channel=UNKNOWN", "recipientUserId=not-a-number",
                "page=not-a-number")) {
            ResponseEntity<Map> response = rest.getForEntity("/api/d/notify/v1/messages?" + query, Map.class);
            assertBadRequest(response);
            assertThat(response.getBody().toString()).doesNotContain("java.", "Method", "NumberFormatException");
        }
    }

    private static HttpHeaders headers(String trace) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Request-Id", trace);
        return headers;
    }

    private ResponseEntity<Map> post(Object body, String key) {
        HttpHeaders headers = headers(UUID.randomUUID().toString());
        headers.set("Idempotency-Key", key);
        return rest.exchange("/api/d/notify/v1/messages", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private static Map<String, Object> request(String key) {
        return new java.util.HashMap<>(Map.of("bizKey", key, "templateCode", "API_BOUNDARY",
                "channel", "LOG", "recipients", List.of(Map.of("userId", 17)), "variables", Map.of()));
    }

    private static void assertBadRequest(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code")).isEqualTo("INVALID_ARGUMENT");
        assertThat(response.getHeaders().getFirst("X-Request-Id")).isNotBlank();
        assertThat(response.getBody().get("traceId")).isEqualTo(response.getHeaders().getFirst("X-Request-Id"));
    }

    private void assertNoMessage(String key) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message WHERE biz_key=?",
                Integer.class, key)).isZero();
    }
}
