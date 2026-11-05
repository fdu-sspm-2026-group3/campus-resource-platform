package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Transactional
class SpaceQueryTest {
    private static final String BASE = "/api/d/space/v1";
    private static final String TS = "TIMESTAMPTZ '2026-10-21 00:00:00+00'";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final KeyPair KEY = keyPair();
    private static final HttpServer JWKS = jwksServer();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    private long roomOne;
    private long roomTwo;
    private long inactiveRoom;
    private long deletedRoom;
    private long fixedSeat;
    private long railSeat;
    private long inactiveSeat;
    private long deletedSeat;
    private String bearer;
    /**
     * 种子基线（R__seed_space.sql 在 Flyway 迁移阶段已写入）。
     * 断言写成"基线 + 本用例夹具"的增量，而不是写死绝对行数：
     * 种子内容调整时这些用例仍只验证"本用例插入了什么、查出了什么"，不会误报。
     */
    private int seedRooms;
    private int seedVisibleRooms;
    private int seedSeats;

    @DynamicPropertySource
    static void identityProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://localhost:" + JWKS.getAddress().getPort() + "/jwks");
    }

    @AfterAll
    static void stopJwks() {
        JWKS.stop(0);
    }

    @BeforeEach
    void fixtures() throws Exception {
        // 先记录种子基线，再插入本用例自己的夹具（事务回滚隔离用例）。
        seedRooms = jdbc.queryForObject("SELECT count(*) FROM room", Integer.class);
        seedVisibleRooms = jdbc.queryForObject(
                "SELECT count(*) FROM room WHERE deleted_at IS NULL", Integer.class);
        seedSeats = jdbc.queryForObject("SELECT count(*) FROM seat", Integer.class);

        // 直接准备本服务的测试数据，避免依赖尚未实现的写接口；事务回滚隔离用例。
        roomOne = room("一号教室", 12, true, false);
        roomTwo = room("二号教室", 13, true, false);
        inactiveRoom = room("停用教室", 12, false, false);
        deletedRoom = room("注销教室", 12, true, true);
        fixedSeat = seat(roomOne, "A01", "FIXED", true, false);
        railSeat = seat(roomOne, "A02", "RAIL", true, false);
        inactiveSeat = seat(roomOne, "A03", "NONE", false, false);
        deletedSeat = seat(roomOne, "A04", "FIXED", true, true);
        seat(roomTwo, "A01", "NONE", true, false);
        bearer = token();
    }

    @Test
    void req_p_022_databaseAndApplicationAreReady() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200))
                .andExpect(jsonPath("$.status").value("UP"));
        assertThat(jdbc.queryForObject("SELECT success FROM flyway_schema_history WHERE version='1'",
                Boolean.class)).isTrue();
        // 基线 + 本用例插入的 4 间教室 / 5 个座位（种子已于迁移阶段写入）
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room", Integer.class))
                .isEqualTo(seedRooms + 4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat", Integer.class))
                .isEqualTo(seedSeats + 5);
    }

    @Test
    void req_d_007_listRoomsExcludesDeleted() throws Exception {
        query("/rooms").andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200))
                // 种子教室同样可见，因此断言的是"基线 + 3 间未删除的本用例教室"
                .andExpect(jsonPath("$", hasSize(seedVisibleRooms + 3)))
                .andExpect(jsonPath("$[*].roomId", hasItems(
                        (int) roomOne, (int) roomTwo, (int) inactiveRoom)))
                .andExpect(jsonPath("$[*].roomId", not(hasItem((int) deletedRoom))));
    }

    @Test
    void req_d_007_filterRoomsByDepartmentAndActive() throws Exception {
        query("/rooms?departmentId=12&active=true").andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].roomId").value(roomOne))
                .andExpect(jsonPath("$[0].departmentId").value(12));
    }

    @Test
    void req_d_007_filterInactiveRooms() throws Exception {
        query("/rooms?active=false").andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].roomId").value(inactiveRoom));
    }

    @Test
    void req_d_007_roomDetailsMatchContract() throws Exception {
        query("/rooms/" + roomOne).andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200))
                .andExpect(jsonPath("$.roomId").value(roomOne))
                .andExpect(jsonPath("$.name").value("一号教室"))
                .andExpect(jsonPath("$.location").value("三号楼2层"))
                .andExpect(jsonPath("$.departmentId").value(12))
                .andExpect(jsonPath("$.capacity").value(60))
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void req_d_007_missingRoomUsesUnifiedError() throws Exception {
        assertThat(notFound("/rooms/9223372036854775807")).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    void req_d_007_deletedRoomIsNotFound() throws Exception {
        assertThat(notFound("/rooms/" + deletedRoom)).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    void req_d_008_listSeatsStaysWithinRoomAndExcludesDeleted() throws Exception {
        query("/rooms/" + roomOne + "/seats").andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200))
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].seatId", containsInAnyOrder(
                        (int) fixedSeat, (int) railSeat, (int) inactiveSeat)));
    }

    @Test
    void req_d_008_filterSeatsBySocketAndActive() throws Exception {
        query("/rooms/" + roomOne + "/seats?powerSocketType=FIXED&active=true")
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200)).andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].seatId").value(fixedSeat));
    }

    @Test
    void req_d_008_seatDetailsMatchContract() throws Exception {
        query("/seats/" + fixedSeat).andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200))
                .andExpect(jsonPath("$.seatId").value(fixedSeat))
                .andExpect(jsonPath("$.roomId").value(roomOne))
                .andExpect(jsonPath("$.seatNo").value("A01"))
                .andExpect(jsonPath("$.powerSocketType").value("FIXED"))
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void req_d_008_missingSeatUsesUnifiedError() throws Exception {
        assertThat(notFound("/seats/9223372036854775807")).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    void req_d_008_deletedSeatIsNotFound() throws Exception {
        assertThat(notFound("/seats/" + deletedSeat)).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    void req_d_008_missingRoomSeatListIsNotFound() throws Exception {
        assertThat(notFound("/rooms/9223372036854775807/seats")).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    void req_d_007_searchMetadataPreservesUnknownFloorAndSupportsCampusVisibility() throws Exception {
        query("/rooms/" + roomOne).andExpect(status().isOk())
                .andExpect(jsonPath("$.floor").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.visibility").value("DEPARTMENT"));
        jdbc.update("UPDATE room SET floor=2,visibility='CAMPUS' WHERE id=?", roomOne);
        query("/rooms/" + roomOne).andExpect(status().isOk())
                .andExpect(jsonPath("$.floor").value(2)).andExpect(jsonPath("$.visibility").value("CAMPUS"));
    }

    @Test
    void req_d_010_weeklyWindowsAreSortedAndExceptionsOverrideThem() throws Exception {
        jdbc.update("INSERT INTO room_weekly_open_window(room_id,day_of_week,start_minute,end_minute,created_at,updated_at) "
                + "VALUES (?,5,810,1440,now(),now()),(?,5,480,720,now(),now())", roomOne, roomOne);
        query("/rooms/" + roomOne + "/open-windows?date=2026-10-23").andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.windows",hasSize(2)))
                .andExpect(jsonPath("$.windows[0].from").value("08:00"))
                .andExpect(jsonPath("$.windows[1].to").value("24:00"))
                .andExpect(jsonPath("$.exceptionReason").value(org.hamcrest.Matchers.nullValue()));
        long exception=jdbc.queryForObject("INSERT INTO room_open_exception(room_id,exception_date,reason,created_at,updated_at) "
                + "VALUES (?,'2026-10-23','节假日',now(),now()) RETURNING id",Long.class,roomOne);
        jdbc.update("INSERT INTO room_open_exception_window(exception_id,start_minute,end_minute,created_at,updated_at) "
                + "VALUES (?,540,600,now(),now())",exception);
        query("/rooms/" + roomOne + "/open-windows?date=2026-10-23").andExpect(status().isOk())
                .andExpect(jsonPath("$.windows",hasSize(1))).andExpect(jsonPath("$.windows[0].from").value("09:00"))
                .andExpect(jsonPath("$.windows[0].to").value("10:00"))
                .andExpect(jsonPath("$.exceptionReason").value("节假日"));
    }

    @Test
    void req_d_010_closedExceptionDoesNotFallBackToWeeklyRules() throws Exception {
        jdbc.update("INSERT INTO room_weekly_open_window(room_id,day_of_week,start_minute,end_minute,created_at,updated_at) "
                + "VALUES (?,5,480,1320,now(),now())", roomOne);
        jdbc.update("INSERT INTO room_open_exception(room_id,exception_date,reason,created_at,updated_at) "
                + "VALUES (?,'2026-10-23','全天关闭',now(),now())",roomOne);
        query("/rooms/"+roomOne+"/open-windows?date=2026-10-23").andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false)).andExpect(jsonPath("$.windows",hasSize(0)));
        jdbc.update("UPDATE room_open_exception SET deleted_at=now() WHERE room_id=?",roomOne);
        query("/rooms/"+roomOne+"/open-windows?date=2026-10-23").andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.windows",hasSize(1)));
    }

    @Test
    void req_d_010_missingInvalidAndAnonymousQueriesAreRejected() throws Exception {
        query("/rooms/"+roomOne+"/open-windows").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        query("/rooms/"+roomOne+"/open-windows?date=invalid").andExpect(status().isBadRequest());
        query("/rooms/9223372036854775807/open-windows?date=2026-10-23").andExpect(status().isNotFound());
        mvc.perform(get(BASE+"/rooms/"+roomOne+"/open-windows?date=2026-10-23"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }


    private ResultActions query(String path) throws Exception {
        return mvc.perform(get(BASE + path).header("Authorization", "Bearer " + bearer));
    }

    private String notFound(String path) throws Exception {
        var result = query(path).andExpect(status().isNotFound()).andReturn();
        var body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("message").asText()).isNotBlank();
        return body.path("code").asText();
    }

    private long room(String name, int department, boolean active, boolean deleted) {
        return jdbc.queryForObject("INSERT INTO room(name,location,department_id,capacity,active,"
                + "created_at,updated_at,deleted_at) VALUES (?, '三号楼2层', ?, 60, ?, "
                + TS + ", " + TS + ", " + (deleted ? TS : "NULL") + ") RETURNING id",
                Long.class, name, department, active);
    }

    private long seat(long room, String number, String socket, boolean active, boolean deleted) {
        return jdbc.queryForObject("INSERT INTO seat(room_id,seat_no,power_socket_type,active,"
                + "created_at,updated_at,deleted_at) VALUES (?, ?, ?, ?, " + TS + ", " + TS
                + ", " + (deleted ? TS : "NULL") + ") RETURNING id", Long.class,
                room, number, socket, active);
    }

    private static KeyPair keyPair() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create test signing key", e);
        }
    }

    private static String encoded(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String unsigned(BigInteger number) {
        byte[] bytes = number.toByteArray();
        return encoded(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static HttpServer jwksServer() {
        try {
            var key = (RSAPublicKey) KEY.getPublic();
            byte[] body = JSON.writeValueAsBytes(Map.of("keys", new Object[]{Map.of(
                    "kty", "RSA", "kid", "g1-03-test", "use", "sig", "alg", "RS256",
                    "n", unsigned(key.getModulus()), "e", unsigned(key.getPublicExponent()))}));
            var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) { output.write(body); }
            });
            server.start();
            return server;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot start test JWKS endpoint", e);
        }
    }

    private static String token() throws Exception {
        long now = Clock.systemUTC().instant().getEpochSecond();
        String header = encoded(JSON.writeValueAsBytes(Map.of("alg", "RS256", "kid", "g1-03-test")));
        String payload = encoded(JSON.writeValueAsBytes(Map.of("sub", "g1-03-reader",
                "iat", now, "exp", now + 300)));
        String input = header + "." + payload;
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(KEY.getPrivate());
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + encoded(signature.sign());
    }
}
