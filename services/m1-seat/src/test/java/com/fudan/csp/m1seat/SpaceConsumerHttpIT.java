package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.infrastructure.DspaceSearchClient;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.SpaceConsumerFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

/** REQ-X-013: public M1 HTTP -> real consumer HTTP -> provider's own PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SpaceConsumerHttpIT {
    private static final SpaceConsumerFixture SPACE = new SpaceConsumerFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> M1_DB = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { SPACE.properties(p); }
    @LocalServerPort int port;
    @Autowired DspaceSearchClient client;
    @Autowired JdbcTemplate jdbc;
    private String admin, student;
    private final List<Long> created = new ArrayList<>();
    @BeforeEach void prepare() throws Exception {
        admin = SPACE.token(12, true);
        student = SPACE.token(12, false);
        SPACE.forwarded.clear();
    }
    @AfterEach void deactivate() throws Exception {
        for (long id : created) SPACE.expect(SPACE.provider("PUT", "/api/d/space/v2/rooms/" + id + "/availability",
                "{\"active\":false,\"reason\":\"测试结束\"}", admin), 200);
    }
    @AfterAll static void stop() { SPACE.close(); }

    @Test void req_x_013_campusNullableDepartmentAndStudentVisibilityWorkAcrossRealHttp() throws Exception {
        long campus = room(null, 2, "CAMPUS"), own = room(12L, 3, "DEPARTMENT");
        long other = room(13L, 4, "DEPARTMENT"), inactive = room(null, 2, "CAMPUS");
        long campusSeat = seat(campus, "school-global", "FIXED", true);
        seat(own, "own-global", "RAIL", true);
        SPACE.expect(SPACE.provider("PUT", "/api/d/space/v2/rooms/" + inactive + "/availability",
                "{\"active\":false,\"reason\":\"停用\"}", admin), 200);
        var detail = SPACE.expect(SPACE.provider("GET", CONSUMER + "/rooms/" + campus, null, student), 200);
        assertThat(detail.path("departmentId").isNull()).isTrue();
        SPACE.expect(SPACE.provider("GET", "/api/d/space/v1/rooms/" + campus, null, student), 404);
        var result = query("/rooms", "2026-11-30T14:00:00+08:00", "2026-11-30T15:00:00+08:00", 200);
        assertThat(ids(result, "roomId")).contains(campus, own).doesNotContain(other, inactive);
        assertThat(result.findValues("name").stream().map(JsonNode::asText).toList())
                .contains("consumer-" + campus, "consumer-" + own);
        var available = query("/rooms/" + campus + "/available-seats", "2026-11-30T14:00:00+08:00",
                "2026-11-30T15:00:00+08:00", 200);
        assertThat(ids(available, "seatId")).containsExactly(campusSeat);
        assertThat(available.get(0).path("seatNo").asText()).isEqualTo("school-global");
        assertThat(available.get(0).path("floor").asInt()).isEqualTo(2);
        assertThat(query("/rooms/" + other + "/available-seats", "2026-11-30T14:00:00+08:00",
                "2026-11-30T15:00:00+08:00", 403).path("code").asText()).isEqualTo("FORBIDDEN_MISSING_PERMISSION");
        assertThat(SPACE.forwarded).isNotEmpty().allSatisfy(call -> {
            assertThat(call.bearer()).isEqualTo("Bearer " + student);
            assertThat(call.caller()).isEqualTo("m1-seat");
            assertThat(call.trace()).isEqualTo("consumer-test");
            assertThat(call.path()).startsWith(CONSUMER + "/rooms");
        });
    }

    @Test void req_x_013_globalAndLegacyNumbersRemainDisplayOnlyWithM1Reservations() throws Exception {
        long room = room(12L, 2, "DEPARTMENT");
        long legacy = seat(room, "legacy-local", "RAIL", false);
        long global = seat(room, "campus-unique", "FIXED", true);
        var available = query("/rooms/" + room + "/available-seats", "2026-11-30T14:00:00+08:00",
                "2026-11-30T15:00:00+08:00", 200);
        assertThat(ids(available, "seatId")).containsExactly(legacy, global);
        assertThat(available.findValues("seatNo").stream().map(JsonNode::asText).toList())
                .containsExactly("legacy-local", "campus-unique");
        var filtered = query("/rooms/" + room + "/available-seats?powerSocketType=FIXED",
                "2026-11-30T14:00:00+08:00", "2026-11-30T15:00:00+08:00", 200);
        assertThat(ids(filtered, "seatId")).containsExactly(global);
        jdbc.update("INSERT INTO seat_reservation(room_id,seat_id,user_id,time_from,time_to,status)"
                        + " VALUES (?,?,900,?,?,'RESERVED')", room, global,
                OffsetDateTime.parse("2026-11-30T14:00:00+08:00"), OffsetDateTime.parse("2026-11-30T15:00:00+08:00"));
        assertThat(ids(query("/rooms/" + room + "/available-seats", "2026-11-30T14:00:00+08:00",
                "2026-11-30T15:00:00+08:00", 200), "seatId")).containsExactly(legacy);
        assertThat(client.seat(global, jwt(), "consumer-test").roomId()).isEqualTo(room);
    }

    @Test void req_x_013_batchQueryMatchesM1StableIdReadsAfterGlobalNumberChange() throws Exception {
        long room = room(12L, 2, "DEPARTMENT");
        long legacy = seat(room, "same-local", "NONE", false);
        long global = seat(room, "registered-before", "FIXED", true);
        SPACE.expect(SPACE.provider("PUT", "/api/d/space/v2/seats/" + global,
                "{\"seatNo\":\"registered-after\",\"powerSocketType\":\"FIXED\",\"active\":true}", admin), 200);
        var bulk = SPACE.expect(SPACE.provider("GET", CONSUMER + "/seats?seatIds=" + global + "," + legacy,
                null, student), 200);
        assertThat(ids(bulk, "seatId")).containsExactly(legacy, global);
        assertThat(bulk.get(0).path("globalNumberRegistered").asBoolean()).isFalse();
        assertThat(bulk.get(1).path("globalNumberRegistered").asBoolean()).isTrue();
        assertThat(bulk.get(1).path("legacySeatNo").asText()).isEqualTo("registered-before");
        assertThat(bulk.get(1).path("seatNo").asText()).isEqualTo("registered-after");
        for (var item : bulk) {
            var consumed = client.seat(item.path("seatId").asLong(), jwt(), "consumer-test");
            assertThat(consumed.roomId()).isEqualTo(item.path("roomId").asLong());
            assertThat(consumed.seat().id()).isEqualTo(item.path("seatId").asLong());
            assertThat(consumed.seat().number()).isEqualTo(item.path("seatNo").asText());
            assertThat(consumed.seat().socket().name()).isEqualTo(item.path("powerSocketType").asText());
        }
        var query = SPACE.expect(SPACE.provider("GET", CONSUMER + "/rooms?departmentId=12&active=true",
                null, student), 200);
        assertThat(ids(query, "roomId")).contains(room);
        var sockets = SPACE.expect(SPACE.provider("GET", CONSUMER + "/rooms/" + room
                + "/seats?powerSocketType=FIXED&active=true", null, student), 200);
        assertThat(ids(sockets, "seatId")).containsExactly(global);
        SPACE.expect(SPACE.provider("GET", CONSUMER + "/seats?seatIds=" + legacy + "," + legacy, null, student), 400);
        SPACE.expect(SPACE.provider("GET", CONSUMER + "/seats?seatIds=" + legacy + ",999999999", null, student), 404);
        assertThat(query("/rooms/" + room + "/available-seats", "2026-11-30T14:00:00+08:00",
                "2026-11-30T15:00:00+08:00", 200).findValues("seatNo").stream().map(JsonNode::asText).toList())
                .containsExactly("same-local", "registered-after");
    }

    @Test void req_x_013_midnightAndDateExceptionsUseRealProviderWindowsInM1() throws Exception {
        long room = room(null, 2, "CAMPUS");
        long seat = seat(room, "midnight-global", "NONE", true);
        rules(room, """
                [{"dayOfWeek":1,"windows":[{"from":"22:00","to":"24:00"}]},
                 {"dayOfWeek":2,"windows":[{"from":"00:00","to":"02:00"}]}]
                """, """
                [{"date":"2026-11-23","windows":[],"reason":"关闭例外"},
                 {"date":"2026-12-01","windows":[],"reason":"跨日关闭"}]
                """);
        var day = SPACE.expect(SPACE.provider("GET", CONSUMER + "/rooms/" + room
                + "/open-windows?date=2026-11-30", null, student), 200);
        assertThat(day.path("windows").get(0).path("to").asText()).isEqualTo("24:00");
        SPACE.forwarded.clear();
        assertThat(ids(query("/rooms/" + room + "/available-seats", "2026-11-30T22:00:00+08:00",
                "2026-12-01T00:00:00+08:00", 200), "seatId")).containsExactly(seat);
        assertThat(SPACE.forwarded.stream().map(Forwarded::path).filter(p -> p.contains("open-windows")).toList())
                .containsExactly(CONSUMER + "/rooms/" + room + "/open-windows?date=2026-11-30");
        assertThat(ids(query("/rooms/" + room + "/available-seats", "2026-12-07T23:00:00+08:00",
                "2026-12-08T01:00:00+08:00", 200), "seatId")).containsExactly(seat);
        var criteria = new com.fudan.csp.m1seat.domain.SeatSearchCriteria(room,
                Instant.parse("2026-12-07T15:00:00Z"), Instant.parse("2026-12-07T17:00:00Z"), null, null, null);
        assertThat(client.windows(criteria, jwt(), "consumer-test")).containsExactly(
                new com.fudan.csp.m1seat.domain.OpenWindow(
                        Instant.parse("2026-12-07T14:00:00Z"), Instant.parse("2026-12-07T18:00:00Z")));
        assertThat(query("/rooms/" + room + "/available-seats", "2026-11-23T22:00:00+08:00",
                "2026-11-23T23:00:00+08:00", 200)).isEmpty();
        assertThat(query("/rooms/" + room + "/available-seats", "2026-11-30T23:00:00+08:00",
                "2026-12-01T01:00:00+08:00", 200)).isEmpty();
        var closed = SPACE.expect(SPACE.provider("GET", CONSUMER + "/rooms/" + room
                + "/open-windows?date=2026-11-23", null, student), 200);
        assertThat(closed.path("exceptionReason").asText()).isEqualTo("关闭例外");
        assertThat(closed.path("available").asBoolean()).isFalse();
    }

    @Test void req_x_013_nonEmptyDateExceptionMustOverrideWeeklyWindowsThroughM1() throws Exception {
        long room = room(null, 2, "CAMPUS");
        long seat = seat(room, "exception-global", "NONE", true);
        rules(room, "[{\"dayOfWeek\":2,\"windows\":[{\"from\":\"00:00\",\"to\":\"02:00\"}]}]",
                "[{\"date\":\"2026-12-01\",\"windows\":[{\"from\":\"00:00\",\"to\":\"00:30\"}],\"reason\":\"缩短开放\"}]");
        var day = SPACE.expect(SPACE.provider("GET", CONSUMER + "/rooms/" + room
                + "/open-windows?date=2026-12-01", null, student), 200);
        assertThat(day.path("exceptionReason").asText()).isEqualTo("缩短开放");
        assertThat(day.path("windows").get(0).path("to").asText()).isEqualTo("00:30");
        assertThat(ids(query("/rooms/" + room + "/available-seats", "2026-12-01T00:00:00+08:00",
                "2026-12-01T00:30:00+08:00", 200), "seatId")).containsExactly(seat);
        assertThat(query("/rooms/" + room + "/available-seats", "2026-12-01T00:00:00+08:00",
                "2026-12-01T01:00:00+08:00", 200)).isEmpty();
    }

    @Test void req_x_013_nullableFloorStaysExplicitAndIdentityScopeFailsClosed() throws Exception {
        long room = room(null, null, "CAMPUS");
        seat(room, "no-floor-global", "NONE", true);
        var consumed = client.room(room, jwt(), "consumer-test");
        assertThat(consumed.floor()).isNull();
        assertThat(consumed.departmentId()).isNull();
        assertThat(consumed.location()).isEqualTo("独立测试楼");
        assertThat(query("/rooms/" + room + "/available-seats", "2026-11-30T14:00:00+08:00",
                "2026-11-30T15:00:00+08:00", 503).path("code").asText()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(query("/rooms", "2026-11-30T14:00:00+08:00", "2026-11-30T15:00:00+08:00", 503)
                .path("code").asText()).isEqualTo("UPSTREAM_UNAVAILABLE");
        SPACE.forwarded.clear();
        student = SPACE.token(0, false);
        assertThat(query("/rooms", "2026-11-30T14:00:00+08:00", "2026-11-30T15:00:00+08:00", 403)
                .path("code").asText()).isEqualTo("FORBIDDEN_MISSING_PERMISSION");
        student += "corrupt";
        assertThat(query("/rooms", "2026-11-30T14:00:00+08:00", "2026-11-30T15:00:00+08:00", 401)
                .path("code").asText()).isEqualTo("UNAUTHENTICATED");
        assertThat(SPACE.forwarded).isEmpty();
    }

    private void rules(long room, String weekly, String exceptions) throws Exception {
        var body = (com.fasterxml.jackson.databind.node.ObjectNode) SPACE.expect(
                SPACE.provider("GET", "/api/d/space/v2/rooms/" + room, null, admin), 200);
        body.remove(List.of("roomId", "active"));
        body.set("weeklyOpenWindows", JSON.readTree(weekly));
        body.set("openWindowExceptions", JSON.readTree(exceptions));
        SPACE.expect(SPACE.provider("PUT", "/api/d/space/v2/rooms/" + room, body.toString(), admin), 200);
    }

    private long room(Long department, Integer floor, String visibility) throws Exception {
        var body = JSON.createObjectNode().put("name", "consumer-new-" + UUID.randomUUID())
                .put("location", "独立测试楼").put("capacity", 20).put("visibility", visibility);
        body.set("departmentId", JSON.valueToTree(department));
        body.set("floor", JSON.valueToTree(floor));
        var weekly = body.putArray("weeklyOpenWindows");
        for (int day = 1; day <= 7; day++) weekly.addObject().put("dayOfWeek", day).putArray("windows")
                .addObject().put("from", "00:00").put("to", "24:00");
        long id = SPACE.expect(SPACE.provider("POST", "/api/d/space/v2/rooms", body.toString(), admin), 201)
                .path("roomId").asLong();
        created.add(id);
        body.put("name", "consumer-" + id);
        SPACE.expect(SPACE.provider("PUT", "/api/d/space/v2/rooms/" + id, body.toString(), admin), 200);
        return id;
    }
    private long seat(long room, String number, String socket, boolean global) throws Exception {
        String version = global ? "v2" : "v1";
        var body = JSON.createObjectNode();
        body.putArray("seats").addObject().put("seatNo", number).put("powerSocketType", socket);
        return SPACE.expect(SPACE.provider("POST", "/api/d/space/" + version + "/rooms/" + room + "/seats:batch",
                body.toString(), admin), 201).get(0).path("seatId").asLong();
    }
    private JsonNode query(String path, String from, String to, int status) throws Exception {
        String separator = path.contains("?") ? "&" : "?";
        return SPACE.expect(SPACE.call("http://localhost:" + port, "GET", "/api/m1/v1" + path + separator
                + "from=" + URLEncoder.encode(from, StandardCharsets.UTF_8) + "&to="
                + URLEncoder.encode(to, StandardCharsets.UTF_8), null, student), status);
    }
    private Jwt jwt() {
        return Jwt.withTokenValue(student).header("alg", "RS256").subject("900").claim("departmentId", 12).build();
    }
    private List<Long> ids(JsonNode array, String key) {
        return array.findValues(key).stream().map(JsonNode::asLong).toList();
    }
}
