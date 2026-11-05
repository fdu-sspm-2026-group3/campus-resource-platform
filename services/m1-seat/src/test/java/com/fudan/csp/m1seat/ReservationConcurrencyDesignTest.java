package com.fudan.csp.m1seat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 设计缺陷回归：座位重叠的数据库级保证，以及上游读取期间不持有教室锁。
 *
 * <p><b>A</b>：并发正确性目前只靠 {@code pg_advisory_xact_lock(7102, roomId)}。
 * 任何不走这条 Java 路径的写入都能造出双预约，而且静默成功。本测试要求
 * 数据库自己能拒绝重叠的有效预约（REQ-M1-004）。</p>
 *
 * <p><b>B</b>：创建预约在事务内先拿教室锁、再做多次跨服务 HTTP。
 * 上游变慢时整间教室的预约请求都排在这把锁后面。本测试要求
 * <b>上游读取期间不得持有 7102 教室锁</b>。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Transactional
class ReservationConcurrencyDesignTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final KeyPair KEY = keyPair();
    private static final String FROM = "2026-10-23T14:00:00+08:00";
    private static final String TO = "2026-10-23T16:00:00+08:00";
    private static final HttpServer UPSTREAM = upstream();

    /** 上游配置接口的延迟；用于让创建请求停在"读配置"这一步。 */
    private static volatile long configDelayMs = 0;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        String base = "http://localhost:" + UPSTREAM.getAddress().getPort();
        p.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/jwks");
        p.add("m1.d-space.base-url", () -> base + "/api/d/space/v1");
        p.add("m1.d-identity.base-url", () -> base + "/api/d/identity/v1");
    }

    @AfterAll
    static void stop() {
        UPSTREAM.stop(0);
    }

    @BeforeEach
    void prepare() {
        configDelayMs = 0;
        jdbc.update("DELETE FROM seat_state_change_log");
        jdbc.update("DELETE FROM seat_reservation");
        jdbc.update("DELETE FROM room_block");
        jdbc.update("DELETE FROM reservation_creation");
    }

    // ---------------------------------------------------------------- 缺陷 A

    @Test
    void req_m1_004_databaseRejectsOverlappingActiveReservation() {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                + "VALUES (101,7,12,?,?,'RESERVED')", OffsetDateTime.parse(FROM), OffsetDateTime.parse(TO));

        // 绕过应用层直接写第二条重叠预约：数据库必须拒绝，而不是静默接受
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                        + "VALUES (101,7,13,?,?,'RESERVED')",
                OffsetDateTime.parse("2026-10-23T15:00:00+08:00"), OffsetDateTime.parse("2026-10-23T17:00:00+08:00")))
                .as("同一座位的重叠有效预约必须被数据库约束拒绝（REQ-M1-004）")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void req_m1_004_touchingAndTerminalStatesAreStillAllowed() {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                + "VALUES (101,7,12,?,?,'RESERVED')", OffsetDateTime.parse(FROM), OffsetDateTime.parse(TO));

        // 首尾相接（左闭右开）不算重叠
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                + "VALUES (101,7,13,?,?,'RESERVED')", OffsetDateTime.parse(TO), OffsetDateTime.parse("2026-10-23T17:00:00+08:00"));

        // 已取消/违约/完成的历史记录可以与有效预约重叠，约束只看 RESERVED/CHECKED_IN
        for (String terminal : List.of("CANCELLED", "VIOLATED", "COMPLETED")) {
            jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                    + "VALUES (101,7,14,?,?,?)", OffsetDateTime.parse(FROM), OffsetDateTime.parse(TO), terminal);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation", Integer.class)).isEqualTo(5);
    }

    @Test
    void req_m1_004_differentSeatsMayOverlap() {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                + "VALUES (101,7,12,?,?,'RESERVED')", OffsetDateTime.parse(FROM), OffsetDateTime.parse(TO));
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                + "VALUES (102,7,13,?,?,'RESERVED')", OffsetDateTime.parse(FROM), OffsetDateTime.parse(TO));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation", Integer.class)).isEqualTo(2);
    }

    // ---------------------------------------------------------------- 缺陷 B

    @Test
    void req_m1_003_upstreamReadsDoNotHoldTheRoomLock() throws Exception {
        String bearer = token(12, List.of("SEAT_BOOK"), 300);
        configDelayMs = 2500;

        var pool = Executors.newFixedThreadPool(2);
        try {
            // 请求进入"读配置"阶段并被上游拖住
            var creating = pool.submit(() -> {
                var response = mvc.perform(post("/api/m1/v1/reservations")
                                .contentType("application/json")
                                .content(JSON.writeValueAsString(Map.of("seatId", 101, "timeFrom", FROM, "timeTo", TO)))
                                .header("Authorization", "Bearer " + bearer)
                                .header("Idempotency-Key", "slow-config"))
                        .andReturn().getResponse();
                // 失败时把响应体带进断言信息，避免只看到状态码
                return response.getStatus() + " " + response.getContentAsString();
            });

            // 等它确实进了上游调用（配置接口已被访问）
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                Thread.sleep(50);
                if (creating.isDone()) break;
            }

            // 只观察锁是否被别的会话持有，不去抢锁——抢锁会反过来阻塞被测请求。
            Integer holders = jdbc.queryForObject(
                    "SELECT count(*) FROM pg_locks "
                            + " WHERE locktype = 'advisory' AND classid = 7102 AND granted "
                            + "   AND pid <> pg_backend_pid()", Integer.class);

            assertThat(holders)
                    .as("上游读取期间不应持有教室锁（7102）：否则上游一慢，整间教室的预约都排在锁后面")
                    .isZero();

            assertThat(creating.get(30, TimeUnit.SECONDS))
                    .as("慢上游不应导致预约失败").startsWith("201 ");
        } finally {
            pool.shutdownNow();
            configDelayMs = 0;
        }
    }

    // ---------------------------------------------------------------- 夹具

    private String token(long sub, List<String> permissions, long ttlSeconds) throws Exception {
        String header = b64("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        long exp = Instant.now().plusSeconds(ttlSeconds).getEpochSecond();
        String payload = b64(JSON.writeValueAsString(Map.of(
                "sub", Long.toString(sub), "permissions", permissions, "departmentId", 12,
                "exp", exp)).getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(KEY.getPrivate());
        signer.update((header + "." + payload).getBytes(StandardCharsets.US_ASCII));
        return header + "." + payload + "." + b64(signer.sign());
    }

    private static String b64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static KeyPair keyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer upstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/jwks", exchange -> {
                var pub = (java.security.interfaces.RSAPublicKey) KEY.getPublic();
                String body = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"k1\",\"use\":\"sig\",\"alg\":\"RS256\",\"n\":\""
                        + Base64.getUrlEncoder().withoutPadding().encodeToString(unsigned(pub.getModulus()))
                        + "\",\"e\":\"" + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(unsigned(pub.getPublicExponent())) + "\"}]}";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.createContext("/api/d/identity/v1/configs/", exchange -> {
                try {
                    long delay = configDelayMs;
                    if (delay > 0) Thread.sleep(delay);
                    String key = exchange.getRequestURI().getPath()
                            .substring("/api/d/identity/v1/configs/".length());
                    int value = key.endsWith("checkin.window-minutes") ? 15 : 4;
                    byte[] bytes = ("{\"key\":\"" + key + "\",\"value\":" + value + ",\"version\":1}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.createContext("/api/d/space/v1/rooms/7", exchange -> respond(exchange,
                    "{\"roomId\":7,\"name\":\"自习室\",\"location\":\"3号楼\",\"departmentId\":12,"
                            + "\"capacity\":60,\"active\":true,\"floor\":2,\"visibility\":\"DEPARTMENT\"}"));
            // 座位字段名是 seatId（DspaceSearchClient.Seat 解析的口径），不是 id
            server.createContext("/api/d/space/v1/rooms/7/seats", exchange -> respond(exchange,
                    "[{\"seatId\":101,\"roomId\":7,\"seatNo\":\"A01\",\"powerSocketType\":\"FIXED\",\"active\":true}]"));
            server.createContext("/api/d/space/v1/seats/101", exchange -> respond(exchange,
                    "{\"seatId\":101,\"roomId\":7,\"seatNo\":\"A01\",\"powerSocketType\":\"FIXED\",\"active\":true}"));
            // DspaceSearchClient.windows 要求 roomId / date / available / windows 四者自洽，
            // 且 date 必须与请求参数一致（见 SeatSearchHttpTest 的 open-windows 桩）
            server.createContext("/api/d/space/v1/rooms/7/open-windows", exchange -> {
                String query = exchange.getRequestURI().getQuery();
                String date = query == null ? "2026-10-23" : query.replace("date=", "");
                respond(exchange, "{\"roomId\":7,\"date\":\"" + date + "\",\"available\":true,"
                        + "\"windows\":[{\"from\":\"08:00\",\"to\":\"22:00\"}],\"exceptionReason\":null}");
            });
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.start();
            return server;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return bytes.length > 1 && bytes[0] == 0 ? java.util.Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }
}
