package com.fudan.csp.m1seat;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(RoomBlockFixture.FixedTime.class)
class RoomBlockHttpTest {
    static final RoomBlockFixture HTTP=new RoomBlockFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @AfterAll static void stop() { HTTP.close(); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void prepare() { clear(jdbc); HTTP.reset(); }
    private ResultActions call(String source,String ref,String body) throws Exception {
        return mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body)
                .header("Authorization","Bearer "+HTTP.token(source.equals("M2_APPROVAL")?"200":"300",300))
                .header("X-Caller-Service",source.equals("M2_APPROVAL")?"m2-room":"m3-ticket")
                .header("Idempotency-Key",source+":"+ref+":block").header("X-Request-Id","block-test"));
    }
    @Test void req_x_001_maintenanceWritesEveryActiveSeatAndPreservesExistingReservations() throws Exception {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) VALUES (101,7,12,?,?,'CHECKED_IN')",
                OffsetDateTime.parse(FROM),OffsetDateTime.parse(TO));
        call("M3_MAINTENANCE","t1",block("M3_MAINTENANCE","t1",null,null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.affectedSeatCount").value(2)).andExpect(jsonPath("$.stateLogCount").value(2))
                .andExpect(jsonPath("$.source").value("M3_MAINTENANCE")).andExpect(jsonPath("$.sourceRef").value("t1"))
                .andExpect(jsonPath("$.alreadyApplied").value(false)).andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(header().string("X-Request-Id","block-test"));
        assertThat(jdbc.queryForList("SELECT seat_id FROM seat_state_change_log ORDER BY seat_id",Long.class))
                .containsExactly(101L,102L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log WHERE source='M3_MAINTENANCE' "
                +"AND source_ref='t1' AND to_status='BLOCKED_BY_MAINTENANCE'",Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation",String.class)).isEqualTo("CHECKED_IN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox",Integer.class)).isOne();
        assertThat(HTTP.auditCalls.get()).isZero();
    }
    @Test void req_x_003_timedApprovalBlocksOnlyItsHalfOpenIntervalAndCreationReadsSameState() throws Exception {
        call("M2_APPROVAL","b1",block("M2_APPROVAL","b1",FROM,TO)).andExpect(status().isOk());
        mvc.perform(get("/api/m1/v1/rooms/7/available-seats").param("from",FROM).param("to",TO)
                .header("Authorization","Bearer "+HTTP.token("12",300))).andExpect(status().isOk())
                .andExpect(content().json("[]"));
        mvc.perform(get("/api/m1/v1/rooms/7/available-seats").param("from",TO).param("to","2026-10-23T17:00:00+08:00")
                .header("Authorization","Bearer "+HTTP.token("12",300))).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
        mvc.perform(post("/api/m1/v1/reservations").contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("seatId",101,"timeFrom",FROM,"timeTo",TO)))
                .header("Authorization","Bearer "+HTTP.token("12",300)).header("Idempotency-Key","booking-after-block"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SEAT_BLOCKED_BY_ROOM"))
                .andExpect(jsonPath("$.details.sourceRef").value("b1"));
    }
    @Test void req_x_006_sameBodyReplaysSnapshotDespiteUpstreamFailureAndDifferentBodyConflicts() throws Exception {
        String body=block("M3_MAINTENANCE","same",null,null);
        String first=call("M3_MAINTENANCE","same",body).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        HTTP.roomStatus=500; HTTP.seatsStatus=500;
        String replay=call("M3_MAINTENANCE","same",body).andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyApplied").value(true)).andReturn().getResponse().getContentAsString();
        var expected=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(first); expected.put("alreadyApplied",true);
        assertThat(JSON.readTree(replay)).isEqualTo(expected);
        call("M3_MAINTENANCE","same",body.replace("业务状态变化","其他理由")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(2);
    }
    @Test void req_x_006_studentForgedCallerWrongSourceExpiredAndMissingTokensAreRejected() throws Exception {
        String body=block("M3_MAINTENANCE","denied",null,null);
        for(String subject:List.of("12","200"))
            mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body)
                    .header("Authorization","Bearer "+HTTP.token(subject,300)).header("X-Caller-Service","m3-ticket")
                    .header("Idempotency-Key","M3_MAINTENANCE:denied:block")).andExpect(status().isForbidden());
        mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body)
                .header("Authorization","Bearer "+HTTP.token("300",-600))).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        assertThat(HTTP.calls.get()).isZero();
    }
    @Test void req_x_006_currentServiceDenialOrOutagePreventsAnyBlock() throws Exception {
        String body = block("M3_MAINTENANCE","revoked",null,null);
        HTTP.serviceAllowed = false;
        call("M3_MAINTENANCE","revoked",body).andExpect(status().isForbidden());
        HTTP.authorizationStatus = 503;
        call("M3_MAINTENANCE","revoked",body).andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox",Integer.class)).isZero();
    }
    @Test void req_x_001_invalidTimesScopeAndBusinessKeyHaveNoSideEffects() throws Exception {
        for(String body:List.of(block("M3_MAINTENANCE","invalid",FROM,null),block("M3_MAINTENANCE","invalid",TO,FROM),
                block("M3_MAINTENANCE","invalid",FROM,FROM),block("M3_MAINTENANCE","invalid",null,null).replace("WHOLE_ROOM","SEAT")))
            call("M3_MAINTENANCE","invalid",body).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        call("M3_MAINTENANCE","wrong-key",block("M3_MAINTENANCE","different-ref",null,null)).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block",Integer.class)).isZero();
    }
    @Test void req_x_001_missingRoomAndUnavailableMasterDataNeverWriteBlocks() throws Exception {
        HTTP.roomStatus=404;
        call("M3_MAINTENANCE","missing",block("M3_MAINTENANCE","missing",null,null)).andExpect(status().isNotFound());
        HTTP.roomStatus=200; HTTP.seatsStatus=500;
        call("M3_MAINTENANCE","outage",block("M3_MAINTENANCE","outage",null,null)).andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isZero();
    }
    @Test void req_x_006_sameSourceReferenceCannotBeReboundToAnotherRoom() throws Exception {
        jdbc.update("INSERT INTO room_block(room_id,source,source_ref) VALUES (8,'M3_MAINTENANCE','existing')");
        call("M3_MAINTENANCE","existing",block("M3_MAINTENANCE","existing",null,null)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ROOM_BLOCK_SOURCE_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT room_id FROM room_block",Long.class)).isEqualTo(8);
    }
    @Test void req_x_006_concurrentRetriesCreateOneBlockAndOneSetOfLogs() throws Exception {
        var pool=Executors.newFixedThreadPool(2); var start=new CountDownLatch(1);
        try {
            var a=pool.submit(()->{ start.await(); return call("M3_MAINTENANCE","race",block("M3_MAINTENANCE","race",null,null))
                    .andReturn().getResponse().getStatus(); });
            var b=pool.submit(()->{ start.await(); return call("M3_MAINTENANCE","race",block("M3_MAINTENANCE","race",null,null))
                    .andReturn().getResponse().getStatus(); });
            start.countDown(); assertThat(List.of(a.get(30,TimeUnit.SECONDS),b.get(30,TimeUnit.SECONDS))).containsOnly(200);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block",Integer.class)).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(2);
        } finally { pool.shutdownNow(); }
    }
}
