package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"m1.reminder.scheduling-enabled=false", "m1.lifecycle.scheduling-enabled=false"})
@AutoConfigureMockMvc
@Testcontainers
@Import(RoomBlockFixture.FixedTime.class)
class ResourceReservationScheduleHttpTest {
    static final String PATH = "/api/m1/v1/operations/reservations";
    static final String RANGE = "?from=2026-10-23&to=2026-10-24";
    static final Instant START = Instant.parse("2026-10-22T16:00:00Z");
    static final Identity HTTP = new Identity();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void reset() { clear(jdbc); HTTP.reset(); HTTP.authCalls.set(0); HTTP.malformed = false; }
    @AfterAll static void close() { HTTP.close(); }

    @Test void req_m1_011_scheduleHasExactlySixFieldsAcrossUsersAndAllStatuses() throws Exception {
        for (String status : List.of("RESERVED", "CHECKED_IN", "COMPLETED", "VIOLATED", "CANCELLED")) {
            seed(700 + status.length(), 9, 100 + status.length(), START.plusSeconds(status.length() * 3600L), status);
        }
        JsonNode page = body(read(RANGE, List.of("STATISTICS_READ")).andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "schedule-test")));
        assertThat(page.path("total").asInt()).isEqualTo(5);
        var statuses = new HashSet<String>();
        for (JsonNode row : page.path("items")) {
            var fields = new HashSet<String>(); row.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).containsExactlyInAnyOrder("reservationId", "roomId", "seatId", "timeFrom", "timeTo", "status");
            statuses.add(row.path("status").asText());
            assertThat(row.path("roomId").asLong()).isEqualTo(9);
        }
        assertThat(statuses).containsExactlyInAnyOrder("RESERVED", "CHECKED_IN", "COMPLETED", "VIOLATED", "CANCELLED");
        assertThat(page.toString()).doesNotContain("userId", "student", "displayName", "contact", "email");
        assertThat(HTTP.calls.get()).isZero();
    }

    @Test void req_m1_011_scheduleUsesHalfOpenOverlapAndStableIdPaging() throws Exception {
        long overlap = seed(901, 7, 101, START.minusSeconds(1800), "COMPLETED");
        long first = seed(902, 7, 102, START, "COMPLETED");
        long second = seed(903, 7, 103, START, "COMPLETED");
        seed(904, 7, 104, START.minusSeconds(3600), "COMPLETED");
        seed(905, 7, 105, START.plusSeconds(86400), "COMPLETED");
        JsonNode page = body(read(RANGE + "&size=2", List.of()).andExpect(status().isOk()));
        assertThat(page.path("total").asInt()).isEqualTo(3);
        assertThat(page.path("items").get(0).path("reservationId").asLong()).isEqualTo(overlap);
        assertThat(page.path("items").get(0).path("timeFrom").asText()).isEqualTo(START.minusSeconds(1800).toString());
        assertThat(page.path("items").get(1).path("reservationId").asLong()).isEqualTo(first);
        JsonNode next = body(read(RANGE + "&size=2&page=1", List.of()).andExpect(status().isOk()));
        assertThat(next.path("items").size()).isEqualTo(1);
        assertThat(next.path("items").get(0).path("reservationId").asLong()).isEqualTo(second);
        read(RANGE + "&page=2147483647", List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test void req_m1_011_scheduleFiltersResourceAndStatusWithoutSpaceLookup() throws Exception {
        seed(901, 7, 101, START, "COMPLETED");
        long match = seed(902, 8, 202, START, "CANCELLED");
        seed(903, 8, 203, START, "VIOLATED");
        read(RANGE + "&roomId=8&seatId=202&status=CANCELLED", List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].reservationId").value(match));
        read(RANGE + "&roomId=999", List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.items").isEmpty());
        assertThat(HTTP.calls.get()).isZero();
    }

    @Test void req_d_003_scheduleUsesCurrentPermissionAndRejectsRevokedOldJwt() throws Exception {
        seed(901, 7, 101, START, "COMPLETED");
        String jwt = HTTP.token("900", 300, List.of("STATISTICS_READ"));
        mvc.perform(get(PATH + RANGE).header("Authorization", "Bearer " + jwt)).andExpect(status().isOk());
        assertThat(HTTP.lastSubject).isEqualTo(900);
        assertThat(HTTP.lastPermission).isEqualTo("STATISTICS_READ");
        HTTP.serviceAllowed = false;
        mvc.perform(get(PATH + RANGE).header("Authorization", "Bearer " + jwt)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION")).andExpect(jsonPath("$.items").doesNotExist());
        assertThat(HTTP.authCalls.get()).isEqualTo(2);
        HTTP.serviceAllowed = true;
        read(RANGE, List.of()).andExpect(status().isOk());
    }

    @Test void req_d_003_scheduleFailsClosedOnMalformedUnavailableOrExpiredIdentity() throws Exception {
        HTTP.authorizationStatus = 503;
        read(RANGE, List.of("STATISTICS_READ")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        assertThat(HTTP.authCalls.get()).isEqualTo(3);
        HTTP.authorizationStatus = 200; HTTP.malformed = true;
        read(RANGE, List.of("STATISTICS_READ")).andExpect(status().isServiceUnavailable());
        HTTP.malformed = false; HTTP.authorizationStatus = 401;
        read(RANGE, List.of("STATISTICS_READ")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH + RANGE)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH + RANGE).header("Authorization", "Bearer " + HTTP.token("900", -600)))
                .andExpect(status().isUnauthorized());
    }

    @Test void req_m1_011_scheduleRejectsInvalidUnknownAndOversizedFilters() throws Exception {
        for (String query : List.of("", "?from=2026-10-23", "?to=2026-10-24",
                "?from=2026-02-30&to=2026-03-02", "?from=2026-10-23&to=2026-10-23",
                "?from=2026-10-24&to=2026-10-23", "?from=2026-10-01&to=2026-11-02",
                RANGE + "&roomId=0", RANGE + "&seatId=-1", RANGE + "&status=UNKNOWN",
                RANGE + "&page=-1", RANGE + "&size=0", RANGE + "&size=101",
                RANGE + "&userId=901", RANGE + "&studentId=901", RANGE + "&foo=bar",
                RANGE + "&roomId=7&roomId=8")) {
            read(query, List.of("STATISTICS_READ")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
        read("?from=2026-10-01&to=2026-11-01", List.of()).andExpect(status().isOk());
    }

    @Test void req_m1_009_scheduleDoesNotGrantForeignPersonalHistory() throws Exception {
        long foreign = seed(901, 7, 101, START, "COMPLETED");
        String token = "Bearer " + HTTP.token("900", 300, List.of("STATISTICS_READ", "SEAT_BOOK"));
        read(RANGE, List.of("STATISTICS_READ")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/m1/v1/reservations?userId=901").header("Authorization", token))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/m1/v1/reservations/" + foreign).header("Authorization", token))
                .andExpect(status().isNotFound());
    }

    private ResultActions read(String query, List<String> permissions) throws Exception {
        return mvc.perform(get(PATH + query).header("Authorization", "Bearer " + HTTP.token("900", 300, permissions))
                .header("X-Request-Id", "schedule-test"));
    }
    private JsonNode body(ResultActions result) throws Exception {
        return JSON.readTree(result.andReturn().getResponse().getContentAsString());
    }
    private long seed(long user, long room, long seat, Instant from, String status) {
        return jdbc.queryForObject("INSERT INTO seat_reservation(user_id,room_id,seat_id,time_from,time_to,status) "
                + "VALUES (?,?,?,?,?,?) RETURNING id", Long.class, user, room, seat,
                Timestamp.from(from), Timestamp.from(from.plusSeconds(3600)), status);
    }
    static class Identity extends RoomBlockFixture {
        final AtomicInteger authCalls = new AtomicInteger();
        volatile boolean malformed;
        volatile long lastSubject;
        volatile String lastPermission;
        Identity() {
            server.createContext("/api/d/identity/v1/authorize", exchange -> {
                authCalls.incrementAndGet();
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                lastSubject = request.path("subjectId").asLong();
                lastPermission = request.path("permission").asText();
                byte[] bytes = JSON.writeValueAsBytes(malformed ? Map.of("allowed", "true") :
                        Map.of("allowed", serviceAllowed, "reason", "CURRENT", "matchedRoles", List.of()));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(authorizationStatus, bytes.length);
                try (var output = exchange.getResponseBody()) { output.write(bytes); }
            });
        }
    }
}
