package com.fudan.csp.m1seat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(RoomBlockFixture.FixedTime.class)
class RoomBlockListHttpTest {
    private static final String PATH = "/api/m1/v1/room-blocks";
    private static final List<String> HISTORY_READ = List.of("SEAT_STATE_HISTORY_READ");
    private static final RoomBlockFixture HTTP = new RoomBlockFixture();

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        HTTP.properties(registry);
    }

    @AfterAll
    static void stop() {
        HTTP.close();
    }

    @BeforeEach
    void seed() {
        RoomBlockFixture.clear(jdbc);
        HTTP.reset();
        insert(7, "M2_APPROVAL", "expired", "ACTIVE", RoomBlockFixture.NOW.minusSeconds(7200));
        insert(7, "M3_MAINTENANCE", "repair", "ACTIVE", RoomBlockFixture.NOW);
        insert(7, "M2_APPROVAL", "future", "ACTIVE", RoomBlockFixture.NOW);
        insert(7, "M3_MAINTENANCE", "released", "RELEASED", RoomBlockFixture.NOW.minusSeconds(3600));
        insert(8, "M2_APPROVAL", "other-room", "ACTIVE", RoomBlockFixture.NOW);
    }

    @Test
    void req_x_005_managerPagesWithinRoomInStableOrder() throws Exception {
        mvc.perform(manager("7").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(4))
                .andExpect(jsonPath("$.items[0].sourceRef").value("future"))
                .andExpect(jsonPath("$.items[1].sourceRef").value("repair"))
                .andExpect(jsonPath("$.items[1].roomId").value(7))
                .andExpect(jsonPath("$.items[1].timeFrom").value(nullValue()))
                .andExpect(jsonPath("$.items[1].timeTo").value(nullValue()))
                .andExpect(jsonPath("$.items[1].reason").value("fixture block"))
                .andExpect(jsonPath("$.items[1].createdAt").value(RoomBlockFixture.NOW.toString()))
                .andExpect(jsonPath("$.items[1].idempotencyKey").doesNotExist());
        mvc.perform(manager("7").param("page", "1").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].sourceRef").value("released"))
                .andExpect(jsonPath("$.items[0].releasedAt").value(RoomBlockFixture.NOW.toString()))
                .andExpect(jsonPath("$.items[1].sourceRef").value("expired"));
        mvc.perform(manager("8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].sourceRef").value("other-room"));
    }

    @Test
    void req_x_005_statusFiltersLifecycleAndEmptyPageKeepsCount() throws Exception {
        mvc.perform(manager("7").param("status", "ACTIVE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].sourceRef").value("future"))
                .andExpect(jsonPath("$.items[2].sourceRef").value("expired"))
                .andExpect(jsonPath("$.items[2].reason").value("历史记录未填写原因"));
        mvc.perform(manager("7").param("status", "RELEASED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].sourceRef").value("released"));
        mvc.perform(manager("7").param("page", "2147483647").param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(4))
                .andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(manager("999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.items").isEmpty());
        assertThat(HTTP.calls.get()).isZero();
    }

    @Test
    void req_x_005_serviceIdentityCannotSeeOtherSourceOrItsCount() throws Exception {
        mvc.perform(request("7", "200", HISTORY_READ).header("X-Caller-Service", "m2-room"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].source").value("M2_APPROVAL"))
                .andExpect(jsonPath("$.items[1].source").value("M2_APPROVAL"));
        mvc.perform(request("7", "300", List.of()).header("X-Caller-Service", "m3-ticket")
                        .param("status", "RELEASED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].sourceRef").value("released"));
    }

    @Test
    void req_x_005_deniesStudentSpoofedHeaderAndMismatchedServiceIdentity() throws Exception {
        mvc.perform(get(PATH).param("roomId", "7"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mvc.perform(request("7", "12", List.of("SEAT_BOOK")).header("X-Caller-Service", "m2-room"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        mvc.perform(request("7", "200", HISTORY_READ).header("X-Caller-Service", "m3-ticket"))
                .andExpect(status().isForbidden());
        mvc.perform(request("7", "300", HISTORY_READ))
                .andExpect(status().isForbidden());
    }

    @Test
    void req_x_005_rejectsMissingRoomAndInvalidFilters() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + HTTP.token("12", 300, HISTORY_READ)))
                .andExpect(status().isBadRequest());
        mvc.perform(manager("0")).andExpect(status().isBadRequest());
        mvc.perform(manager("7").param("status", "UNKNOWN"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        mvc.perform(manager("7").param("page", "-1")).andExpect(status().isBadRequest());
        mvc.perform(manager("7").param("size", "0")).andExpect(status().isBadRequest());
        mvc.perform(manager("7").param("size", "101")).andExpect(status().isBadRequest());
    }

    private MockHttpServletRequestBuilder manager(String roomId) throws Exception {
        return request(roomId, "12", HISTORY_READ);
    }

    private MockHttpServletRequestBuilder request(String roomId, String subject, List<String> permissions)
            throws Exception {
        return get(PATH).param("roomId", roomId)
                .header("Authorization", "Bearer " + HTTP.token(subject, 300, permissions));
    }

    private void insert(long room, String source, String ref, String status, Instant created) {
        boolean timed = source.equals("M2_APPROVAL");
        jdbc.update("""
                INSERT INTO room_block(room_id, source, source_ref, time_from, time_to, reason, status,
                                       idempotency_key, created_at, released_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, room, source, ref, timed ? Timestamp.from(created.plusSeconds(1800)) : null,
                timed ? Timestamp.from(created.plusSeconds(3600)) : null,
                ref.equals("expired") ? null : "fixture block", status,
                "test-" + ref, Timestamp.from(created),
                status.equals("RELEASED") ? Timestamp.from(RoomBlockFixture.NOW) : null);
    }
}
