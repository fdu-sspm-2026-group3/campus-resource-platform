package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.http.ResponseEntity;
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
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** G2-15-T1a / REQ-M2-002、003、006：HTTP 夹具仅提供外部契约，提交与持久化由真实 M2 执行。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RoomBookingSubmissionFixture.TestTime.class)
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class RoomBookingSubmissionFixture {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
    static final OffsetDateTime FROM = OffsetDateTime.parse("2026-12-02T09:00:00+08:00");
    static final String TRACE = "22222222-2222-4222-8222-222222222222";
    static final String IDEMPOTENCY_KEY = "submission-success";
    // 这些 ID 仅用于隔离测试库与 HTTP 夹具。
    static final long ROOM = 73001;
    static final long APPLICANT = 1024;
    static final long APPROVER = 2048;
    static final String CONFIG_KEY = "m2.room." + ROOM + ".max-booking-minutes";
    static final String IDENTITY = "/api/d/identity/v1";
    static final String ROOM_PATH = "/api/d/space/v1/rooms/" + ROOM;
    static final String AVAILABILITY_PATH = "/api/m1/v1/availability-check";
    static final KeyPair KEY = testKey();
    static final String APPLICANT_TOKEN = token(APPLICANT);
    static final String SERVICE_TOKEN = token(9001);
    static final List<Call> CALLS = new CopyOnWriteArrayList<>();
    static HttpServer UPSTREAM;
    static volatile String configValue = "60";
    static volatile int configStatus = 200;
    static volatile long configVersion = 3;
    static volatile CountDownLatch configGate;
    static volatile AvailabilityReply availabilityReply;
    static ExecutorService upstreamWorkers;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    long flowId;

    @TestConfiguration(proxyBeanMethods = false)
    static class TestTime {
        @Bean
        Clock submissionClock() { return CLOCK; }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + UPSTREAM.getAddress().getPort();
        registry.add("csp.identity.base-url", () -> base + IDENTITY);
        registry.add("csp.identity.read-timeout-ms", () -> 100);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> base + IDENTITY + "/.well-known/jwks.json");
        registry.add("csp.space.base-url", () -> base + "/api/d/space/v1");
        registry.add("csp.seat.base-url", () -> base + "/api/m1/v1");
        registry.add("csp.seat.service-token", () -> SERVICE_TOKEN);
        registry.add("csp.seat.connect-timeout-ms", () -> 1000);
        registry.add("csp.seat.read-timeout-ms", () -> 100);
    }

    @BeforeAll
    static void startUpstream() { UPSTREAM = upstream(); }

    @BeforeEach
    void prepare() {
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        CALLS.clear();
        configValue = "60";
        configStatus = 200;
        configVersion = 3;
        configGate = null;
        availabilityReply = new AvailabilityReply(200, Map.of("roomId", ROOM, "bookable", true,
                "conflicts", List.of(), "totalSeats", 30, "occupiedSeats", 0), null);
        // 仅清理当前 Testcontainers 数据，避免不同场景共享业务状态。
        jdbc.execute("TRUNCATE booking_submission_receipt, approval_record, approval_node, room_booking, "
                + "approval_flow_node, approval_flow_version RESTART IDENTITY CASCADE");
        flowId = jdbc.queryForObject("INSERT INTO approval_flow_version(room_id, version_no, is_active) "
                + "VALUES (?, 1, TRUE) RETURNING id", Long.class, ROOM);
        jdbc.update("INSERT INTO approval_flow_node(flow_version_id, level, approver_user_id) VALUES (?, 1, ?)",
                flowId, APPROVER);
    }

    @AfterAll
    static void stopUpstream() throws InterruptedException {
        UPSTREAM.stop(0);
        upstreamWorkers.shutdownNow();
        if (!upstreamWorkers.awaitTermination(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("HTTP fixture workers did not stop");
        }
    }

    ResponseEntity<String> submit(String idempotencyKey, int minutes, long applicant) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token(applicant));
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        headers.set("X-Request-Id", TRACE);
        var request = Map.of("roomId", ROOM, "date", FROM.toLocalDate().toString(),
                "timeFrom", FROM.toString(), "timeTo", FROM.plusMinutes(minutes).toString(),
                "purpose", "课程小组讨论", "expectedAttendees", 2, "contactPhone", "00000000000");
        return http.postForEntity("/api/m2/v1/room-bookings", new HttpEntity<>(request, headers), String.class);
    }

    List<Long> businessRows() {
        return List.of(jdbc.queryForObject("SELECT count(*) FROM room_booking", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM approval_node", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM approval_record", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM booking_submission_receipt", Long.class));
    }

    private static HttpServer upstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstreamWorkers = Executors.newCachedThreadPool();
            server.setExecutor(upstreamWorkers);
            server.createContext("/", RoomBookingSubmissionFixture::handle);
            server.start();
            return server;
        } catch (IOException failure) { throw new IllegalStateException(failure); }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        byte[] request = exchange.getRequestBody().readAllBytes();
        CALLS.add(new Call(path, exchange.getRequestMethod(), query(exchange),
                request.length == 0 ? JSON.createObjectNode() : JSON.readTree(request),
                exchange.getRequestHeaders().getFirst("X-Caller-Service"),
                ("Bearer " + APPLICANT_TOKEN).equals(authorization), ("Bearer " + SERVICE_TOKEN).equals(authorization)));
        Object body;
        int status = 200;
        if (path.equals(IDENTITY + "/.well-known/jwks.json")) {
            RSAPublicKey key = (RSAPublicKey) KEY.getPublic();
            body = Map.of("keys", List.of(Map.of("kty", "RSA", "kid", "submission-test", "use", "sig",
                    "alg", "RS256", "n", unsigned(key.getModulus()), "e", unsigned(key.getPublicExponent()))));
        } else if (path.equals(IDENTITY + "/authorize")) {
            body = Map.of("allowed", true, "reason", "PERMISSION_GRANTED", "matchedRoles", List.of("TEACHER"));
        } else if (path.equals(IDENTITY + "/configs/" + CONFIG_KEY)) {
            CountDownLatch gate = configGate;
            if (gate != null) {
                try { gate.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            body = JSON.readTree("{\"key\":\"" + CONFIG_KEY + "\",\"value\":" + configValue + ",\"version\":" + configVersion + ","
                    + "\"updatedAt\":\"2026-12-01T00:00:00Z\",\"updatedBy\":null}");
            status = configStatus;
            if (status != 200) {
                body = Map.of("code", status == 404 ? "CONFIG_KEY_NOT_FOUND" : "UPSTREAM_UNAVAILABLE",
                        "message", "测试配置读取失败", "traceId", TRACE, "details", Map.of());
            }
            exchange.getResponseHeaders().set("ETag", "\"" + configVersion + "\"");
        } else if (path.equals(ROOM_PATH)) {
            body = Map.of("roomId", ROOM, "name", "测试教室", "location", "测试楼", "departmentId", 12,
                    "capacity", 30, "active", true, "floor", 2, "visibility", "CAMPUS");
        } else if (path.equals(AVAILABILITY_PATH)) {
            // 每个请求冻结响应，避免超时后的迟到处理读取下一个测试场景。
            AvailabilityReply reply = availabilityReply;
            if (reply.gate() != null) {
                try { reply.gate().await(10, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            status = reply.status();
            body = reply.body();
        } else {
            status = 404;
            body = Map.of("code", "RESOURCE_NOT_FOUND", "message", "未登记的测试接口", "traceId", TRACE, "details", Map.of());
        }
        try (exchange) {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("X-Request-Id", TRACE);
            exchange.getResponseHeaders().set("X-Service-Version", "fixture/1.0");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> result = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) return result;
        for (String item : raw.split("&")) {
            String[] pair = item.split("=", 2);
            result.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.length == 2 ? pair[1] : "", StandardCharsets.UTF_8));
        }
        return result;
    }

    private static KeyPair testKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException failure) { throw new IllegalStateException(failure); }
    }

    private static String token(long subject) {
        try {
            String header = encoded(JSON.writeValueAsBytes(Map.of("alg", "RS256", "kid", "submission-test")));
            String claims = encoded(JSON.writeValueAsBytes(Map.of("sub", Long.toString(subject),
                    "roles", List.of("TEACHER"), "permissions", List.of("ROOM_BOOKING_SUBMIT"),
                    "iat", CLOCK.instant().minusSeconds(60).getEpochSecond(),
                    "exp", CLOCK.instant().plusSeconds(3600).getEpochSecond())));
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(KEY.getPrivate());
            signer.update((header + "." + claims).getBytes(StandardCharsets.US_ASCII));
            return header + "." + claims + "." + encoded(signer.sign());
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private static String unsigned(BigInteger number) {
        byte[] bytes = number.toByteArray();
        return encoded(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static String encoded(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    record AvailabilityReply(int status, Object body, CountDownLatch gate) { }

    // 失败输出只记录凭证匹配结果，避免泄露 JWT。
    record Call(String path, String method, Map<String, String> query, JsonNode body,
                        String caller, boolean applicantCredential, boolean serviceCredential) { }
}
