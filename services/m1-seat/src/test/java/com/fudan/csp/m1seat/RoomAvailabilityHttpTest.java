package com.fudan.csp.m1seat;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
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
class RoomAvailabilityHttpTest {
    static final SeatReadFixture HTTP=new SeatReadFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @AfterAll static void stop() { HTTP.close(); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @BeforeEach void resetState() { HTTP.resetRead(); clear(jdbc); }
    MockHttpServletRequestBuilder query() { return get("/api/m1/v1/availability-check").param("roomId","7").param("from",FROM).param("to",TO); }
    ResultActions check(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization","Bearer "+HTTP.token("200",300))
                .header("X-Caller-Service","m2-room").header("X-Request-Id","availability-test"));
    }
    void reservation(long seat,String status,String from,String to) {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,status,time_from,time_to) VALUES (?,7,12,?,?,?)",
                seat,status,OffsetDateTime.parse(from),OffsetDateTime.parse(to));
    }
    void blockRow(String source,String ref,String status,String from,String to) {
        jdbc.update("INSERT INTO room_block(room_id,source,source_ref,status,time_from,time_to) VALUES (7,?,?,?,?,?)",
                source,ref,status,from==null?null:OffsetDateTime.parse(from),to==null?null:OffsetDateTime.parse(to));
    }
    @Test void req_m2_006_freeRoomAcceptsFractionalTimesAndReturnsVersionedReadonlySnapshot() throws Exception {
        check(get("/api/m1/v1/availability-check").param("roomId","7")
                .param("from","2026-10-23T14:15:00+08:00").param("to","2026-10-23T15:45:00+08:00"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roomId").value(7))
                .andExpect(jsonPath("$.bookable").value(true)).andExpect(jsonPath("$.conflicts").isEmpty())
                .andExpect(jsonPath("$.totalSeats").value(2)).andExpect(jsonPath("$.occupiedSeats").value(0))
                .andExpect(header().string("X-Request-Id","availability-test")).andExpect(header().exists("X-Service-Version"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox",Integer.class)).isZero();
    }
    @Test void req_m2_006_countsDistinctReservedAndCheckedInEvenForInactiveAndRemovedSeats() throws Exception {
        for(long seat:List.of(101L,102L,103L,999L)) reservation(seat,"RESERVED",FROM,TO);
        // 座位 101 的另一条记录必须与 FROM~TO 首尾相接而不能重叠：
        // V4 的排他约束要求同一座位同一时刻只能有一条 RESERVED/CHECKED_IN。
        // 本用例验证的是"按座位去重计数"，首尾相接同样落在查询区间内且仍属同一座位。
        reservation(101,"CHECKED_IN",TO,"2026-10-23T18:00:00+08:00");
        reservation(104,"CANCELLED",FROM,TO); reservation(105,"COMPLETED",FROM,TO); reservation(106,"VIOLATED",FROM,TO);
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                .andExpect(jsonPath("$.totalSeats").value(2)).andExpect(jsonPath("$.occupiedSeats").value(4))
                .andExpect(jsonPath("$.conflicts.length()").value(1))
                .andExpect(jsonPath("$.conflicts[0].type").value("SEAT_RESERVATION"))
                .andExpect(jsonPath("$.conflicts[0].count").value(4))
                .andExpect(jsonPath("$.conflicts[0].sampleSeatNos").value(org.hamcrest.Matchers.contains("A101","A102","A103")));
    }
    @Test void req_m2_006_reportsAllOverlaidSourcesInStableOrderAndIgnoresReleasedOrAdjacentBlocks() throws Exception {
        blockRow("M3_MAINTENANCE","t1","ACTIVE",null,null);
        blockRow("M2_APPROVAL","b2","ACTIVE",FROM,TO); blockRow("M2_APPROVAL","b1","ACTIVE",FROM,TO);
        blockRow("M3_MAINTENANCE","released","RELEASED",null,null);
        blockRow("M2_APPROVAL","adjacent","ACTIVE",TO,"2026-10-23T18:00:00+08:00");
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                .andExpect(jsonPath("$.conflicts.length()").value(3))
                .andExpect(jsonPath("$.conflicts[0].sourceRef").value("b1"))
                .andExpect(jsonPath("$.conflicts[1].sourceRef").value("b2"))
                .andExpect(jsonPath("$.conflicts[2].type").value("ROOM_BLOCK"))
                .andExpect(jsonPath("$.conflicts[2].source").value("M3_MAINTENANCE"))
                .andExpect(jsonPath("$.conflicts[2].sourceRef").value("t1"));
    }
    @Test void req_m2_006_inactiveMasterStillReportsOpeningBlockAndReservationConflicts() throws Exception {
        HTTP.roomActive=false; HTTP.windows=List.of();
        blockRow("M2_APPROVAL","blocked","ACTIVE",FROM,TO); reservation(101,"CHECKED_IN",FROM,TO);
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                .andExpect(jsonPath("$.conflicts.length()").value(4))
                .andExpect(jsonPath("$.conflicts[0].type").value("UNAVAILABLE_MASTER"))
                .andExpect(jsonPath("$.conflicts[1].type").value("OUT_OF_OPEN_WINDOW"))
                .andExpect(jsonPath("$.conflicts[2].sourceRef").value("blocked"))
                .andExpect(jsonPath("$.conflicts[3].count").value(1));
    }
    @Test void req_m2_006_emptyRoomOrOnlyInactiveSeatsAreNotBookable() throws Exception {
        for(var seats:List.of(List.<Map<String,Object>>of(),List.of(seat(101,false)))) {
            HTTP.seats=seats;
            check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                    .andExpect(jsonPath("$.totalSeats").value(0))
                    .andExpect(jsonPath("$.conflicts[0].type").value("UNAVAILABLE_MASTER"));
        }
    }
    @Test void req_m2_006_halfOpenBoundariesAndInactiveReservationStatesDoNotConflict() throws Exception {
        reservation(101,"RESERVED","2026-10-23T12:00:00+08:00",FROM);
        reservation(102,"CHECKED_IN",TO,"2026-10-23T18:00:00+08:00");
        reservation(101,"CANCELLED",FROM,TO);
        blockRow("M2_APPROVAL","before","ACTIVE","2026-10-23T12:00:00+08:00",FROM);
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(true))
                .andExpect(jsonPath("$.occupiedSeats").value(0)).andExpect(jsonPath("$.conflicts").isEmpty());
    }
    @Test void req_m2_006_nanosecondOverlapAtEitherBoundaryDoesNotLoseExistingOccupancy() throws Exception {
        reservation(101,"RESERVED",FROM,TO); blockRow("M2_APPROVAL","nano-edge","ACTIVE",FROM,TO);
        for(String[] pair:new String[][]{
                {"2026-10-23T13:59:59.999999999+08:00","2026-10-23T14:00:00.000000001+08:00"},
                {"2026-10-23T15:59:59.999999999+08:00","2026-10-23T16:00:00.000000001+08:00"}})
            check(get("/api/m1/v1/availability-check").param("roomId","7").param("from",pair[0]).param("to",pair[1]))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                    .andExpect(jsonPath("$.occupiedSeats").value(1)).andExpect(jsonPath("$.conflicts.length()").value(2));
    }
    @Test void req_m2_006_openingGapsRejectWhileAdjacentAndCrossMidnightWindowsCoverInterval() throws Exception {
        HTTP.windows=List.of(Map.of("from","14:00","to","15:00"),Map.of("from","15:01","to","16:00"));
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                .andExpect(jsonPath("$.conflicts[0].type").value("OUT_OF_OPEN_WINDOW"));
        HTTP.windows=List.of(Map.of("from","14:00","to","15:00"),Map.of("from","15:00","to","16:00"));
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(true));
        HTTP.windows=List.of(Map.of("from","00:00","to","24:00"));
        check(get("/api/m1/v1/availability-check").param("roomId","7").param("from","2026-10-23T23:30:00+08:00")
                .param("to","2026-10-24T00:30:00+08:00")).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(true));
    }
    @Test void req_m2_006_onlyM2VerifiedServiceSubjectAndMatchingCallerAreAccepted() throws Exception {
        for(String subject:List.of("12","300")) mvc.perform(query().header("Authorization","Bearer "+HTTP.token(subject,300))
                .header("X-Caller-Service","m2-room")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        for(String caller:List.of("","m3-ticket")) mvc.perform(query().header("Authorization","Bearer "+HTTP.token("200",300))
                .header("X-Caller-Service",caller)).andExpect(status().isForbidden());
        mvc.perform(query()).andExpect(status().isUnauthorized());
        mvc.perform(query().header("Authorization","Bearer "+HTTP.token("200",-600)))
                .andExpect(status().isUnauthorized());
        assertThat(HTTP.calls.get()).isZero();
    }
    @Test void req_m2_006_invalidOrMissingIdsAndTimesFailBeforeDspace() throws Exception {
        for(String id:List.of("0","-1","abc")) check(get("/api/m1/v1/availability-check")
                .param("roomId",id).param("from",FROM).param("to",TO)).andExpect(status().isBadRequest());
        for(String[] pair:new String[][]{{FROM,""},{"",TO},{TO,FROM},{FROM,FROM},{"bad",TO},{"2026-10-23T14:00:00",TO}}) {
            var r=get("/api/m1/v1/availability-check").param("roomId","7");
            if(!pair[0].isEmpty()) r.param("from",pair[0]); if(!pair[1].isEmpty()) r.param("to",pair[1]);
            check(r).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
        check(get("/api/m1/v1/availability-check").param("from",FROM).param("to",TO)).andExpect(status().isBadRequest());
        assertThat(HTTP.calls.get()).isZero();
    }
    @Test void req_m2_006_master404OrAnyDependencyFailureNeverReturnsBookable() throws Exception {
        HTTP.roomStatus=404;
        check(query()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        HTTP.roomStatus=500;
        check(query()).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        HTTP.roomStatus=200; HTTP.seatsStatus=500;
        check(query()).andExpect(status().isServiceUnavailable());
        HTTP.seatsStatus=200; HTTP.windowStatus=500;
        check(query()).andExpect(status().isServiceUnavailable());
        HTTP.windowStatus=200; HTTP.seats=List.of(Map.of("seatId",101));
        check(query()).andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isZero();
    }
    @Test void req_m2_006_samplesAtMostFiveSeatsSortedByIdWithoutUserOrBookingDetails() throws Exception {
        var seats=new ArrayList<Map<String,Object>>();
        for(long id=110;id>=101;id--) { seats.add(seat(id,true)); reservation(id,"RESERVED",FROM,TO); }
        HTTP.seats=seats;
        var response=check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.occupiedSeats").value(10))
                .andExpect(jsonPath("$.conflicts[0].sampleSeatNos").value(org.hamcrest.Matchers.contains("A101","A102","A103","A104","A105")))
                .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("userId","reservationId","operator");
    }
    @Test void req_m2_006_actualBlockReleaseWritesBecomeVisibleAndCheckDoesNotWriteMoreLogs() throws Exception {
        String body=block("M2_APPROVAL","approval",FROM,TO);
        mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body)
                .header("Authorization","Bearer "+HTTP.token("200",300)).header("X-Caller-Service","m2-room")
                .header("Idempotency-Key","M2_APPROVAL:approval:block")).andExpect(status().isOk());
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                .andExpect(jsonPath("$.conflicts[0].sourceRef").value("approval"));
        mvc.perform(post("/api/m1/v1/room-blocks:release").contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("source","M2_APPROVAL","sourceRef","approval","reason","撤销")))
                .header("Authorization","Bearer "+HTTP.token("200",300)).header("X-Caller-Service","m2-room")
                .header("Idempotency-Key","M2_APPROVAL:approval:release")).andExpect(status().isOk());
        check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(4);
    }
    @Test void req_m2_006_blockAndBookingReadsShareOneSnapshotDuringConcurrentCommit() throws Exception {
        var executor=Executors.newSingleThreadExecutor();
        try(var writer=dataSource.getConnection()) {
            writer.setAutoCommit(false);
            try(var statement=writer.createStatement()) { statement.execute("LOCK TABLE seat_reservation IN ACCESS EXCLUSIVE MODE"); }
            var result=executor.submit(()->check(query()).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            // The block SELECT has acquired its snapshot before the reservation SELECT waits on this table lock.
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(()->Boolean.TRUE.equals(
                    jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_locks WHERE relation='seat_reservation'::regclass "
                            +"AND mode='AccessShareLock' AND NOT granted)",Boolean.class)));
            try(var statement=writer.prepareStatement("INSERT INTO seat_reservation(seat_id,room_id,user_id,status,time_from,time_to) "
                    +"VALUES (101,7,12,'RESERVED',?,?)")) {
                statement.setObject(1,OffsetDateTime.parse(FROM)); statement.setObject(2,OffsetDateTime.parse(TO)); statement.executeUpdate();
            }
            try(var statement=writer.createStatement()) {
                statement.executeUpdate("INSERT INTO room_block(room_id,source,source_ref) VALUES (7,'M3_MAINTENANCE','concurrent')");
            }
            writer.commit();
            var before=JSON.readTree(result.get(10,TimeUnit.SECONDS));
            assertThat(before.path("bookable").asBoolean()).isTrue(); assertThat(before.path("occupiedSeats").asInt()).isZero();
            assertThat(before.path("conflicts").size()).isZero();
            check(query()).andExpect(status().isOk()).andExpect(jsonPath("$.bookable").value(false))
                    .andExpect(jsonPath("$.occupiedSeats").value(1)).andExpect(jsonPath("$.conflicts.length()").value(2));
        } finally { executor.shutdownNow(); }
    }
    @Test void req_m1_004_roomPreflightAndSeatSearchAgreeOnEachSharedAvailabilityRule() throws Exception {
        HTTP.department=12; HTTP.seats=List.of(seat(101,true));
        for(int scenario=0;scenario<5;scenario++) {
            clear(jdbc); HTTP.roomActive=true; HTTP.windows=List.of(Map.of("from","00:00","to","24:00"));
            if(scenario==1) HTTP.roomActive=false;
            if(scenario==2) HTTP.windows=List.of();
            if(scenario==3) blockRow("M3_MAINTENANCE","parity","ACTIVE",null,null);
            if(scenario==4) reservation(101,"RESERVED",FROM,TO);
            boolean room=JSON.readTree(check(query()).andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                    .path("bookable").asBoolean();
            var seats=mvc.perform(get("/api/m1/v1/rooms/7/available-seats").param("from",FROM).param("to",TO)
                    .header("Authorization","Bearer "+HTTP.token("12",300))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(room).isEqualTo(scenario==0); assertThat(JSON.readTree(seats).size()).isEqualTo(room?1:0);
        }
    }
}
