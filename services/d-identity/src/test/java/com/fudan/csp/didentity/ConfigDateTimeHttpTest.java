package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

/** Real PG timestamps and HTTP serialization; no mocked controller or outer transaction. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "d-identity.audit.scheduler-enabled=false")
@Testcontainers
class ConfigDateTimeHttpTest {
    private static final String BASE = "/api/d/identity/v1";
    private static final String KEY = "m1.booking.max-hours";
    private static final String RFC3339 = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}"
            + "(?:\\.\\d+)?(?:Z|[+-]\\d{2}:\\d{2})";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-25T21:04:23+08:00", "2026-11-25T21:04:23.1+08:00",
            "2026-11-25T21:04:23.12+08:00", "2026-11-25T21:04:23.123+08:00",
            "2026-11-25T21:04:23.1234+08:00", "2026-11-25T21:04:23.62992+08:00",
            "2026-11-25T21:04:23.123456+08:00"})
    void req_d_005_pgPrecisionListAndDetailAreRfc3339AndSameInstant(String timestamp) throws Exception {
        var loginHeaders = new HttpHeaders();
        loginHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        var login = http.exchange(BASE + "/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "demo.admin", "password", "Admin#2026",
                        "channel", "WEB"), loginHeaders), String.class);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        String token = json.readTree(login.getBody()).path("accessToken").asText();
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        assertThat(jdbc.update("UPDATE system_config SET updated_at=CAST(? AS timestamptz) WHERE config_key=?",
                timestamp, KEY)).isEqualTo(1);
        var list = http.exchange(BASE + "/configs", HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(list.getStatusCode().value()).isEqualTo(200);
        JsonNode found = null;
        for (JsonNode row : json.readTree(list.getBody()).path("items")) {
            if (KEY.equals(row.path("key").asText())) found = row;
        }
        assertThat(found).as("the committed configuration must be returned by HTTP list").isNotNull();
        var detail = http.exchange(BASE + "/configs/" + KEY, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
        assertThat(detail.getStatusCode().value()).isEqualTo(200);
        String listStamp = found.path("updatedAt").asText();
        String detailStamp = json.readTree(detail.getBody()).path("updatedAt").asText();
        assertThat(listStamp).matches(RFC3339).isEqualTo(detailStamp);
        assertThat(OffsetDateTime.parse(listStamp).toInstant())
                .isEqualTo(OffsetDateTime.parse(timestamp).toInstant());
        assertThat(jdbc.queryForObject("SELECT updated_at FROM system_config WHERE config_key=?",
                OffsetDateTime.class, KEY).toInstant()).isEqualTo(OffsetDateTime.parse(timestamp).toInstant());
        // Only synthetic fixture timestamps reach output, never login bodies or JWTs.
        org.slf4j.LoggerFactory.getLogger(ConfigDateTimeHttpTest.class)
                .info("CONFIG_DATE_TIME_HTTP timestamp={}", listStamp);
    }
}
