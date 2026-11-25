package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "d-identity.audit.scheduler-enabled=false")
@Testcontainers
class ServicePasswordHttpTest {
    private static final String BASE = "/api/d/identity/v1";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;

    @BeforeEach
    void req_d_002_useHttpClientThatExposesAuthenticationErrorResponses() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ASCII73", "ASCII128", "UNICODE25", "UNICODE80"})
    void req_d_002_servicePasswordsKeepEveryCharacter(String example) {
        String password = switch (example) {
            case "ASCII73" -> "A".repeat(72) + "x";
            case "ASCII128" -> "A".repeat(127) + "x";
            case "UNICODE25" -> "界".repeat(24) + "甲";
            default -> "😀".repeat(79) + "甲";
        };
        String wrongTail = password.substring(0, password.length() - 1) + "乙";
        verifyPassword(password, wrongTail);
    }

    @Test
    void req_d_002_legacy72BytePasswordDoesNotAcceptExtraSuffix() {
        verifyPassword("A".repeat(72), "A".repeat(72) + "appended");
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 129})
    void req_d_002_servicePasswordLengthCountsUnicodeCharacters(int characters) {
        String admin = admin(), username = username();
        ResponseEntity<JsonNode> response = issue(username, "😀".repeat(characters), admin);
        try {
            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(response.getBody().path("code").asText()).isEqualTo("INVALID_ARGUMENT");
        } finally {
            if (response.getStatusCode().value() == 201) revoke(response.getBody().path("id").asLong(), admin);
        }
    }

    private void verifyPassword(String password, String wrong) {
        String admin = admin(), username = username();
        ResponseEntity<JsonNode> created = issue(username, password, admin);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        try {
            ResponseEntity<JsonNode> correct = login(username, password);
            assertThat(correct.getStatusCode().value()).isEqualTo(200);
            assertThat(correct.getBody().path("accessToken").asText()).isNotBlank();
            ResponseEntity<JsonNode> rejected = login(username, wrong);
            assertThat(rejected.getStatusCode().value()).isEqualTo(401);
            assertThat(rejected.getBody().path("code").asText()).isEqualTo("BAD_CREDENTIALS");
        } finally {
            revoke(created.getBody().path("id").asLong(), admin);
        }
    }

    private String admin() {
        ResponseEntity<JsonNode> response = login("demo.admin", "Admin#2026");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody().path("accessToken").asText();
    }

    private String username() {
        return "pwd." + UUID.randomUUID().toString();
    }

    private ResponseEntity<JsonNode> login(String username, String password) {
        return call("/auth/login", HttpMethod.POST, Map.of(
                "username", username, "password", password, "channel", "WEB"), null);
    }

    private ResponseEntity<JsonNode> issue(String username, String password, String admin) {
        return call("/admin/service-accounts", HttpMethod.POST, Map.of(
                "username", username, "password", password, "service", "m2-room",
                "permissions", List.of("AUDIT_SUBMIT")), admin);
    }

    private void revoke(long id, String admin) {
        assertThat(call("/admin/service-accounts/" + id, HttpMethod.DELETE, null, admin)
                .getStatusCode().value()).isEqualTo(204);
    }

    private ResponseEntity<JsonNode> call(String path, HttpMethod method, Object body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(BASE + path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
