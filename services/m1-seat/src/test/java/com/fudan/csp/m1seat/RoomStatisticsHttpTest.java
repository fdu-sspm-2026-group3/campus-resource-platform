package com.fudan.csp.m1seat;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(RoomBlockFixture.FixedTime.class)
class RoomStatisticsHttpTest {
    private static final String PATH = "/api/m1/v1/statistics/rooms";
    private static final String RANGE = "?from=2026-10-23&to=2026-10-25";
    private static final String PERMISSION = "STATISTICS_READ";
    private static final SpaceFixture HTTP = new SpaceFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }

    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @AfterAll static void stop() { HTTP.close(); }
    @BeforeEach void reset() { clear(jdbc); HTTP.reset(); HTTP.windowsStatus = 200; }

    @Test void req_m1_011_statisticsRequiresSignedDedicatedPermission() throws Exception {
        mvc.perform(get(PATH + RANGE).header("X-Caller-Service", "m1-seat"))
                .andExpect(status().isUnauthorized());
        query(RANGE, "SEAT_BOOK").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        assertThat(HTTP.calls.get()).isZero();
        query(RANGE + "&roomId=7", PERMISSION).andExpect(status().isOk())
                .andExpect(jsonPath("$.rooms[0].roomId").value(7));
    }

    @Test void req_m1_011_matchesHandCalculatedHoursTurnoverAndPeakBins() throws Exception {
        booking(7,101,23,"09:00",23,"10:30","COMPLETED");
        booking(7,101,23,"10:00",23,"11:00","COMPLETED");
        booking(7,102,23,"12:00",23,"14:00","CHECKED_IN");
        booking(7,102,24,"08:30",24,"09:30","RESERVED");
        booking(7,103,23,"09:00",23,"13:00","COMPLETED");
        booking(7,101,23,"11:00",23,"12:00","CANCELLED");
        booking(7,101,23,"11:00",23,"12:00","VIOLATED");
        booking(7,102,22,"23:00",23,"01:00","COMPLETED");
        booking(7,102,25,"00:00",25,"01:00","COMPLETED");
        booking(8,104,23,"09:00",23,"10:00","COMPLETED");
        jdbc.update("INSERT INTO room_block(room_id,source,source_ref) VALUES (7,'M3_MAINTENANCE','maintenance')");
        violation(7,1,22,"23:59");
        violation(7,2,23,"00:00");
        violation(7,3,24,"23:59");
        violation(7,4,25,"00:00");
        violation(8,5,23,"00:00");
        query(RANGE + "&roomId=7", PERMISSION).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("v1"))
                .andExpect(jsonPath("$.timezone").value("Asia/Shanghai"))
                .andExpect(jsonPath("$.from").value("2026-10-23"))
                .andExpect(jsonPath("$.to").value("2026-10-25"))
                .andExpect(jsonPath("$.rooms.length()").value(1))
                .andExpect(jsonPath("$.rooms[0].openSeatHours").value(9))
                .andExpect(jsonPath("$.rooms[0].reservedSeatHours").value(3))
                .andExpect(jsonPath("$.rooms[0].utilizationRate").value(org.hamcrest.Matchers.closeTo(1.0/3, 0.000001)))
                .andExpect(jsonPath("$.rooms[0].completedReservations").value(3))
                .andExpect(jsonPath("$.rooms[0].activeSeatCount").value(2))
                .andExpect(jsonPath("$.rooms[0].turnoverRate").value(1.5))
                .andExpect(jsonPath("$.rooms[0].violationCount").value(2))
                .andExpect(jsonPath("$.rooms[0].peakHours[*].hour").value(contains(9,10,12)))
                .andExpect(jsonPath("$.rooms[0].peakHours[0].reservedSeatHours").value(1))
                .andExpect(jsonPath("$.rooms[0].peakHours[1].reservedSeatHours").value(1))
                .andExpect(jsonPath("$.rooms[0].peakHours[2].reservedSeatHours").value(1))
                .andExpect(jsonPath("$.rooms[0].userId").doesNotExist());
    }

    @Test void req_m1_011_listsAllRoomsAndKeepsZeroDenominatorNull() throws Exception {
        booking(8,104,23,"09:00",23,"10:00","COMPLETED");
        violation(8,5,23,"00:00");
        query(RANGE, PERMISSION).andExpect(status().isOk())
                .andExpect(jsonPath("$.rooms[*].roomId").value(contains(7,8,9)))
                .andExpect(jsonPath("$.rooms[0].utilizationRate").value(0))
                .andExpect(jsonPath("$.rooms[1].openSeatHours").value(0))
                .andExpect(jsonPath("$.rooms[1].activeSeatCount").value(0))
                .andExpect(jsonPath("$.rooms[1].utilizationRate").hasJsonPath())
                .andExpect(jsonPath("$.rooms[1].utilizationRate").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.rooms[1].turnoverRate").hasJsonPath())
                .andExpect(jsonPath("$.rooms[1].turnoverRate").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.rooms[1].completedReservations").value(1))
                .andExpect(jsonPath("$.rooms[1].violationCount").value(1))
                .andExpect(jsonPath("$.rooms[2].activeSeatCount").value(0))
                .andExpect(jsonPath("$.rooms[2].turnoverRate").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.rooms[2].peakHours").isEmpty());
    }

    @Test void req_m1_011_rejectsInvalidRangesAndDoesNotFabricateUpstreamMetrics() throws Exception {
        for (String query : List.of("?from=2026-10-23","?from=2026-10-25&to=2026-10-23",
                "?from=2026-10-23&to=2026-10-23","?from=2026-02-30&to=2026-03-02",RANGE+"&roomId=0")) {
            query(query, PERMISSION).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
        assertThat(HTTP.calls.get()).isZero();
        query(RANGE+"&roomId=99", PERMISSION).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        HTTP.windowsStatus=503;
        query(RANGE+"&roomId=7", PERMISSION).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
    }

    private ResultActions query(String parameters, String permission) throws Exception {
        return mvc.perform(get(PATH + parameters).header("Authorization",
                "Bearer " + HTTP.token("900", 300, List.of(permission))));
    }

    private void booking(int room, int seat, int startDay, String start, int endDay, String end, String status) {
        jdbc.update("INSERT INTO seat_reservation(room_id,seat_id,user_id,time_from,time_to,status) VALUES (?,?,900,?,?,?)",
                room, seat, at(startDay, start), at(endDay, end), status);
    }
    private void violation(int room, int id, int day, String time) {
        jdbc.update("INSERT INTO seat_violation(reservation_id,user_id,room_id,seat_id,reason,occurred_at) "
                +"VALUES (?,900,?,101,'CHECKIN_TIMEOUT',?)", id, room, at(day,time));
    }
    private static Timestamp at(int day, String hour) {
        return Timestamp.from(OffsetDateTime.parse("2026-10-"+day+"T"+hour+":00+08:00").toInstant());
    }

    private static class SpaceFixture extends RoomBlockFixture {
        private static final String PREFIX = "/api/d/space/v1/rooms";
        volatile int windowsStatus = 200;

        SpaceFixture() {
            server.createContext(PREFIX, exchange -> {
                calls.incrementAndGet();
                String tail = exchange.getRequestURI().getPath().substring(PREFIX.length());
                Object body;
                int status = 200;
                if (tail.isEmpty()) {
                    body = List.of(room(9,true), room(7,true), room(8,false));
                } else {
                    String[] parts = tail.substring(1).split("/");
                    int id = Integer.parseInt(parts[0]);
                    if (id < 7 || id > 9) {
                        body = Map.of();
                        status = 404;
                    } else if (parts.length == 1) {
                        body = room(id,id!=8);
                    } else if (parts[1].equals("seats")) {
                        body = id == 7 ? List.of(seat(101,true), seat(102,true), seat(103,false))
                                : List.of(Map.of("seatId", 104, "roomId", id, "seatNo", "B1", "powerSocketType", "NONE", "active", true));
                    } else {
                        String date = exchange.getRequestURI().getQuery().substring("date=".length());
                        var windows = id != 7 ? List.of() : date.endsWith("23")
                                ? List.of(window("09:30","12:00"), window("11:30","13:00"))
                                : List.of(window("09:00","10:00"));
                        body = Map.of("roomId", id, "date", date, "available", !windows.isEmpty(), "windows", windows);
                        status = windowsStatus;
                    }
                }
                byte[] bytes = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
        }
        private static Map<String, Object> room(int id, boolean active) {
            return Map.of("roomId", id, "name", "教室"+id, "departmentId", 12, "visibility", "DEPARTMENT",
                    "capacity", 30, "active", active, "floor", 2);
        }
        private static Map<String, String> window(String from, String to) { return Map.of("from",from,"to",to); }
    }
}
