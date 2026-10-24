package com.fudan.csp.m1seat;

import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(RoomBlockFixture.FixedTime.class)
class SeatStateHistoryHttpTest {
    static final SeatReadFixture HTTP=new SeatReadFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @AfterAll static void stop() { HTTP.close(); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void resetState() { HTTP.resetRead(); clear(jdbc); }
    ResultActions read(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization","Bearer "+HTTP.permissionToken("900",List.of("SEAT_STATE_HISTORY_READ")))
                .header("X-Request-Id","history-test"));
    }
    void log(long seat,String source,String ref,String from,String to,String occurred) {
        jdbc.update("INSERT INTO seat_state_change_log(seat_id,room_id,source,source_ref,from_status,to_status,reason,operator,occurred_at) "
                +"VALUES (?,7,?,?,?,?,NULL,NULL,?)",seat,source,ref,from,to,OffsetDateTime.parse(occurred));
    }
    @Test void req_x_005_ordersByOccurrenceThenIdAndPreservesAllSourcesAndNullableHistory() throws Exception {
        log(101,"M3_MAINTENANCE","t1","AVAILABLE","BLOCKED_BY_MAINTENANCE",TO);
        log(101,"M1_SELF",null,null,"RESERVED",FROM);
        log(101,"M2_APPROVAL","b1","RESERVED","BLOCKED_BY_APPROVAL",TO);
        log(102,"M1_SELF","other",null,"RESERVED",FROM);
        var response=read(get("/api/m1/v1/seat-states/101/history")).andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id","history-test"))
                .andExpect(header().exists("X-Service-Version")).andExpect(jsonPath("$.seatId").value(101))
                .andExpect(jsonPath("$.seatNo").value("A101")).andExpect(jsonPath("$.roomId").value(7))
                .andExpect(jsonPath("$.records.length()").value(3))
                .andExpect(jsonPath("$.records[0].source").value("M1_SELF"))
                .andExpect(jsonPath("$.records[1].sourceRef").value("t1"))
                .andExpect(jsonPath("$.records[2].sourceRef").value("b1"))
                .andExpect(jsonPath("$.records[2].toStatus").value("BLOCKED_BY_APPROVAL"))
                .andReturn().getResponse();
        var record=JSON.readTree(response.getContentAsString()).path("records").get(0);
        for(String field:List.of("fromStatus","sourceRef","reason","operator")) {
            assertThat(record.has(field)).isTrue(); assertThat(record.get(field).isNull()).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(4);
    }
    @Test void req_m1_010_filtersHalfOpenAndAcceptsEquivalentTimeZones() throws Exception {
        log(101,"M1_SELF","early",null,"RESERVED","2026-10-23T13:59:59+08:00");
        log(101,"M2_APPROVAL","included",null,"BLOCKED_BY_APPROVAL",FROM);
        log(101,"M3_MAINTENANCE","excluded",null,"BLOCKED_BY_MAINTENANCE",TO);
        read(get("/api/m1/v1/seat-states/101/history").param("from","2026-10-23T06:00:00Z").param("to",TO))
                .andExpect(status().isOk()).andExpect(jsonPath("$.records.length()").value(1))
                .andExpect(jsonPath("$.records[0].sourceRef").value("included"));
    }
    @Test void req_m1_010_nanosecondBoundsPreserveHalfOpenLogMembership() throws Exception {
        log(101,"M1_SELF","edge",null,"RESERVED",FROM);
        read(get("/api/m1/v1/seat-states/101/history").param("from","2026-10-23T14:00:00.000000001+08:00")
                .param("to","2026-10-23T14:00:00.000000999+08:00"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.records").isEmpty());
        read(get("/api/m1/v1/seat-states/101/history").param("from","2026-10-23T13:59:59.999999999+08:00")
                .param("to","2026-10-23T14:00:00.000000001+08:00"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.records[0].sourceRef").value("edge"));
    }
    @Test void req_m1_010_emptyAndInactiveSeatsRemainQueryableAcrossDepartments() throws Exception {
        read(get("/api/m1/v1/seat-states/103/history")).andExpect(status().isOk())
                .andExpect(jsonPath("$.seatNo").value("A103")).andExpect(jsonPath("$.records").isEmpty());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isZero();
    }
    @Test void req_x_005_requiresExactPermissionArrayAndValidSignatureBeforeAnyUpstreamAccess() throws Exception {
        for(Object permissions:List.of(List.of("SEAT_BOOK"),List.of(),"SEAT_STATE_HISTORY_READ"))
            mvc.perform(get("/api/m1/v1/seat-states/101/history")
                    .header("Authorization","Bearer "+HTTP.permissionToken("900",permissions))
                    .header("X-Caller-Service","admin")).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        mvc.perform(get("/api/m1/v1/seat-states/101/history")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/m1/v1/seat-states/101/history").header("Authorization","Bearer "+HTTP.token("900",-600)))
                .andExpect(status().isUnauthorized());
        assertThat(HTTP.calls.get()).isZero();
    }
    @Test void req_m1_010_rejectsInvalidIdsMissingPairsAndInvalidIntervals() throws Exception {
        for(String id:List.of("0","-1","abc")) read(get("/api/m1/v1/seat-states/"+id+"/history"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        for(String[] pair:new String[][]{{FROM,""},{"",TO},{TO,FROM},{FROM,FROM},{"bad",TO},{"2026-10-23T14:00:00",TO}}) {
            var r=get("/api/m1/v1/seat-states/101/history");
            if(!pair[0].isEmpty()) r.param("from",pair[0]); if(!pair[1].isEmpty()) r.param("to",pair[1]);
            read(r).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
        assertThat(HTTP.calls.get()).isZero();
    }
    @Test void req_x_005_missingMasterIs404AndUpstreamFailureNeverBecomesEmptyHistory() throws Exception {
        read(get("/api/m1/v1/seat-states/999/history")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        HTTP.seatStatus=500;
        read(get("/api/m1/v1/seat-states/101/history")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        assertThat(HTTP.calls.get()).isEqualTo(4);
    }
    @Test void req_x_005_readsRealBookingBlockAndReleaseLogsWithoutReconstructingCurrentState() throws Exception {
        HTTP.seats=List.of(seat(101,true));
        HTTP.department=12;
        mvc.perform(post("/api/m1/v1/reservations").contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("seatId",101,"timeFrom",FROM,"timeTo",TO)))
                .header("Authorization","Bearer "+HTTP.token("12",300)).header("Idempotency-Key","history-booking"))
                .andExpect(status().isCreated());
        HTTP.department=99;
        String body=block("M3_MAINTENANCE","ticket",null,null);
        mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body)
                .header("Authorization","Bearer "+HTTP.token("300",300)).header("X-Caller-Service","m3-ticket")
                .header("Idempotency-Key","M3_MAINTENANCE:ticket:block")).andExpect(status().isOk());
        mvc.perform(post("/api/m1/v1/room-blocks:release").contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("roomId",7,"source","M3_MAINTENANCE","sourceRef","ticket","reason","完成")))
                .header("Authorization","Bearer "+HTTP.token("300",300)).header("X-Caller-Service","m3-ticket")
                .header("Idempotency-Key","M3_MAINTENANCE:ticket:release")).andExpect(status().isOk());
        read(get("/api/m1/v1/seat-states/101/history")).andExpect(status().isOk())
                .andExpect(jsonPath("$.records.length()").value(3))
                .andExpect(jsonPath("$.records[1].toStatus").value("BLOCKED_BY_MAINTENANCE"))
                .andExpect(jsonPath("$.records[0].source").value("M1_SELF"))
                .andExpect(jsonPath("$.records[2].toStatus").value("RESERVED"))
                .andExpect(jsonPath("$.records[2].sourceRef").value("ticket"));
    }
}
