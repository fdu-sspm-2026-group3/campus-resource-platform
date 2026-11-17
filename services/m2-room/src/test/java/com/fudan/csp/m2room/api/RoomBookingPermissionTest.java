package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/** G2-14 / REQ-M2-001：身份服务只提供 HTTP 契约响应，被测 M2 及数据库均真实运行。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RoomBookingPermissionTest.TestTime.class)
@Testcontainers
class RoomBookingPermissionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IDENTITY_BASE = "/api/d/identity/v1";
    private static final String REQUEST_ID = "11111111-1111-4111-8111-111111111111";
    private static final Clock TEST_CLOCK = Clock.fixed(Clock.systemUTC().instant(), ZoneOffset.UTC);
    private static final KeyPair KEY = testKey();
    private static final List<AuthorizationCall> CALLS = new CopyOnWriteArrayList<>();
    private static volatile int identityStatus = 200;
    private static volatile String expectedAuthorization;
    private static final HttpServer IDENTITY = identityServer();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;
    private List<Long> rowsBefore;
    private String idempotencyKey;

    @TestConfiguration(proxyBeanMethods = false)
    static class TestTime {
        @Bean
        Clock permissionTestClock() {
            return TEST_CLOCK;
        }
    }

    @DynamicPropertySource
    static void identityProperties(DynamicPropertyRegistry properties) {
        String base = "http://127.0.0.1:" + IDENTITY.getAddress().getPort() + IDENTITY_BASE;
        // 这是后续 M2 接入的配置边界；测试不通过共享 Java 类调用身份服务。
        properties.add("csp.identity.base-url", () -> base);
        properties.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> base + "/.well-known/jwks.json");
    }

    @AfterAll
    static void stopIdentity() {
        IDENTITY.stop(0);
    }

    @BeforeEach
    void preparePermissionScenario(TestInfo testInfo) {
        // HttpURLConnection 的流式 POST 在 401 时先抛异常，导致无法检查真实错误响应。
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        identityStatus = 200;
        expectedAuthorization = null;
        CALLS.clear();
        rowsBefore = businessRows();
        idempotencyKey = testInfo.getTestMethod().orElseThrow().getName();
    }

    @Test
    void req_m2_001_missing_submit_permission_is_forbidden() throws Exception {
        ResponseEntity<String> response = submit(token(List.of("STUDENT"), List.of()));
        assertRejected(response, 403, "FORBIDDEN_MISSING_PERMISSION", true);
    }

    @Test
    void req_m2_001_role_or_token_claim_does_not_override_authorization_denial() throws Exception {
        ResponseEntity<String> response = submit(token(List.of("TEACHER"), List.of("ROOM_BOOKING_SUBMIT")));
        assertRejected(response, 403, "FORBIDDEN_MISSING_PERMISSION", true);
    }

    @Test
    void req_m2_001_unauthenticated_submission_is_rejected() throws Exception {
        ResponseEntity<String> response = submit(null);
        assertRejected(response, 401, "UNAUTHENTICATED", false);
    }

    @Test
    void req_m2_001_invalid_signature_is_rejected_before_authorization() throws Exception {
        String valid = token(List.of("TEACHER"), List.of("ROOM_BOOKING_SUBMIT"));
        int signatureStart = valid.lastIndexOf('.') + 1;
        byte[] signature = Base64.getUrlDecoder().decode(valid.substring(signatureStart));
        signature[0] ^= 1;
        ResponseEntity<String> response = submit(valid.substring(0, signatureStart) + encoded(signature));
        assertRejected(response, 401, "UNAUTHENTICATED", false);
    }

    @Test
    void req_m2_001_authorization_unavailable_does_not_create_booking() throws Exception {
        identityStatus = 503;
        ResponseEntity<String> response = submit(token(List.of("TEACHER"), List.of("ROOM_BOOKING_SUBMIT")));
        assertRejected(response, 503, "UPSTREAM_UNAVAILABLE", true);
    }

    private ResponseEntity<String> submit(String bearer) {
        expectedAuthorization = bearer == null ? null : "Bearer " + bearer;
        var day = clock.instant().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().plusDays(1);
        var from = day.atTime(9, 0).atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set("X-Request-Id", REQUEST_ID);
        headers.set("Idempotency-Key", idempotencyKey);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        Map<String, Object> body = Map.of("roomId", 7, "date", day.toString(),
                "timeFrom", from.toString(), "timeTo", from.plusHours(1).toString(),
                "purpose", "测试教室申请权限", "expectedAttendees", 2, "contactPhone", "00000000000");
        return http.postForEntity("/api/m2/v1/room-bookings", new HttpEntity<>(body, headers), String.class);
    }

    private void assertRejected(ResponseEntity<String> response, int status, String code,
                                boolean authorizationExpected) throws IOException {
        JsonNode error = response.getBody() == null ? JSON.createObjectNode() : JSON.readTree(response.getBody());
        List<AuthorizationCall> calls = List.copyOf(CALLS);
        List<Long> rowsAfter = businessRows();
        SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(response.getStatusCode().value()).as("M2 HTTP status").isEqualTo(status);
            softly.assertThat(error.path("code").asText()).as("contract error code").isEqualTo(code);
            softly.assertThat(error.path("message").asText()).as("readable message").isNotBlank();
            softly.assertThat(error.path("traceId").asText()).as("traceId").isEqualTo(REQUEST_ID);
            softly.assertThat(rowsAfter).as("room_booking / approval_node / approval_record unchanged")
                    .isEqualTo(rowsBefore);
            if (!authorizationExpected) {
                softly.assertThat(calls).as("unauthenticated request must not query permissions").isEmpty();
            } else {
                if (identityStatus == 200) {
                    softly.assertThat(calls).as("one normal authorization decision").hasSize(1);
                } else {
                    softly.assertThat(calls.size()).as("initial attempt plus at most two retries").isBetween(1, 3);
                }
                for (AuthorizationCall call : calls) {
                    softly.assertThat(call.method()).as("authorize HTTP method").isEqualTo("POST");
                    softly.assertThat(call.body().path("subjectId").asLong()).as("subject from verified JWT")
                            .isEqualTo(1024L);
                    softly.assertThat(call.body().path("permission").asText()).as("central permission code")
                            .isEqualTo("ROOM_BOOKING_SUBMIT");
                    softly.assertThat(call.callerService()).as("service caller header").isEqualTo("m2-room");
                    softly.assertThat(call.applicantTokenForwarded())
                            .as("authorize must receive the applicant's original bearer token").isTrue();
                }
            }
        });
    }

    private List<Long> businessRows() {
        return List.of(jdbc.queryForObject("SELECT count(*) FROM room_booking", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM approval_node", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM approval_record", Long.class));
    }

    private String token(List<String> roles, List<String> permissions) throws Exception {
        String header = encoded(JSON.writeValueAsBytes(Map.of("alg", "RS256", "typ", "JWT", "kid", "g2-14-test")));
        long issued = clock.instant().minusSeconds(60).getEpochSecond();
        long expires = clock.instant().plus(Duration.ofHours(1)).getEpochSecond();
        String claims = encoded(JSON.writeValueAsBytes(Map.of("sub", "1024", "roles", roles,
                "permissions", permissions, "iat", issued, "exp", expires)));
        byte[] signingInput = (header + "." + claims).getBytes(StandardCharsets.US_ASCII);
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(KEY.getPrivate());
        signer.update(signingInput);
        byte[] signature = signer.sign();
        // 防止错误的测试令牌让权限测试因认证失败而“假红”。密钥仅存于内存。
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(KEY.getPublic());
        verifier.update(signingInput);
        assertThat(verifier.verify(signature)).as("test JWT signature").isTrue();
        return header + "." + claims + "." + encoded(signature);
    }

    private static HttpServer identityServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(IDENTITY_BASE + "/.well-known/jwks.json", exchange -> {
                RSAPublicKey key = (RSAPublicKey) KEY.getPublic();
                respond(exchange, 200, Map.of("keys", List.of(Map.of("kty", "RSA", "kid", "g2-14-test",
                        "use", "sig", "alg", "RS256", "n", unsigned(key.getModulus()),
                        "e", unsigned(key.getPublicExponent())))));
            });
            server.createContext(IDENTITY_BASE + "/authorize", exchange -> {
                CALLS.add(new AuthorizationCall(exchange.getRequestMethod(),
                        JSON.readTree(exchange.getRequestBody()),
                        exchange.getRequestHeaders().getFirst("X-Caller-Service"),
                        expectedAuthorization != null && expectedAuthorization.equals(
                                exchange.getRequestHeaders().getFirst("Authorization"))));
                Object body = identityStatus == 200
                        ? Map.of("allowed", false, "reason", "PERMISSION_DENIED", "matchedRoles", List.of())
                        : Map.of("code", "UPSTREAM_UNAVAILABLE", "message", "测试身份服务暂不可用",
                                "traceId", REQUEST_ID, "details", Map.of());
                respond(exchange, identityStatus, body);
            });
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot start identity HTTP test fixture", exception);
        }
    }

    private static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        try (exchange) {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static KeyPair testKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot generate ephemeral test key", exception);
        }
    }

    private static String unsigned(BigInteger number) {
        byte[] bytes = number.toByteArray();
        return encoded(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static String encoded(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // 只保存凭证是否正确转发，避免失败报告打印完整令牌。
    private record AuthorizationCall(String method, JsonNode body, String callerService,
                                     boolean applicantTokenForwarded) { }
}
