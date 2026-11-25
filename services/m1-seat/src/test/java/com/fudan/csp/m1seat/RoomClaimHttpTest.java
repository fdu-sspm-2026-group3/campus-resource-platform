package com.fudan.csp.m1seat;

import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(RoomBlockFixture.FixedTime.class)
class RoomClaimHttpTest {
    static final RoomBlockFixture HTTP = new RoomBlockFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @AfterAll static void stop() { HTTP.close(); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void reset() { clear(jdbc); HTTP.reset(); }

    private MvcResult claim(String ref, String body) throws Exception {
        return mvc.perform(post("/api/m1/v1/room-blocks:claim").contentType("application/json").content(body)
                .header("Authorization", "Bearer " + HTTP.token("200", 300))
                .header("X-Caller-Service", "m2-room").header("Idempotency-Key", "M2_APPROVAL:" + ref + ":block")
                .header("X-Request-Id", "claim-test")).andReturn();
    }

    private void reservation(String from, String to) {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status)"
                + " VALUES (101,7,12,?,?,'RESERVED')", OffsetDateTime.parse(from), OffsetDateTime.parse(to));
    }

    @Test void req_m2_006_claimConflictingReservationHasDurableNegativeReceipt() throws Exception {
        reservation(FROM, TO);
        String body = block("M2_APPROVAL", "conflict", FROM, TO);
        var first = claim("conflict", body);
        assertThat(first.getResponse().getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(first.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("ROOM_TIME_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log", Integer.class)).isZero();
        jdbc.update("UPDATE seat_reservation SET status='CANCELLED'");
        HTTP.roomStatus = 503;
        var replay = claim("conflict", body);
        assertThat(replay.getResponse().getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(replay.getResponse().getContentAsString()))
                .isEqualTo(JSON.readTree(first.getResponse().getContentAsString()));
        var changed = claim("conflict", body.replace("业务状态变化", "不同的申请原因"));
        assertThat(changed.getResponse().getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(changed.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_claim_conflict_receipt", Integer.class)).isOne();
    }

    @Test void req_x_003_claimSuccessPreservesHalfOpenIntervalAndReplay() throws Exception {
        reservation(TO, "2026-10-23T17:00:00+08:00");
        String body = block("M2_APPROVAL", "available", FROM, TO);
        var first = claim("available", body);
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(first.getResponse().getContentAsString()).path("affectedSeatCount").asInt())
                .isEqualTo(2);
        HTTP.seatsStatus = 503;
        var replay = claim("available", body);
        assertThat(replay.getResponse().getStatus()).isEqualTo(200);
        var expected = (com.fasterxml.jackson.databind.node.ObjectNode)
                JSON.readTree(first.getResponse().getContentAsString());
        expected.put("alreadyApplied", true);
        assertThat(JSON.readTree(replay.getResponse().getContentAsString())).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox", Integer.class)).isOne();
    }

    @Test void req_m2_006_claimAndPersonalReservationHaveExactlyOneResourceWinner() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var room = pool.submit(() -> {
                start.await();
                return claim("race", block("M2_APPROVAL", "race", FROM, TO)).getResponse().getStatus();
            });
            var seat = pool.submit(() -> {
                start.await();
                return mvc.perform(post("/api/m1/v1/reservations").contentType("application/json")
                        .content(JSON.writeValueAsString(Map.of("seatId", 101, "timeFrom", FROM, "timeTo", TO)))
                        .header("Authorization", "Bearer " + HTTP.token("12", 300))
                        .header("Idempotency-Key", "personal-race")).andReturn().getResponse().getStatus();
            });
            start.countDown();
            int roomStatus = room.get(30, TimeUnit.SECONDS), seatStatus = seat.get(30, TimeUnit.SECONDS);
            assertThat(List.of(roomStatus, seatStatus)).contains(409);
            assertThat(roomStatus == 200 && seatStatus == 409 || roomStatus == 409 && seatStatus == 201).isTrue();
            assertThat(jdbc.queryForObject("SELECT (SELECT count(*) FROM room_block)"
                    + " + (SELECT count(*) FROM seat_reservation WHERE status='RESERVED')", Integer.class)).isOne();
        } finally { pool.shutdownNow(); }
    }

    @Test void req_m2_006_existingMaintenanceBlockPreventsClaimWithoutChangingItsSource() throws Exception {
        jdbc.update("INSERT INTO room_block(room_id,source,source_ref) VALUES (7,'M3_MAINTENANCE','repair')");
        var result = claim("blocked", block("M2_APPROVAL", "blocked", FROM, TO));
        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT source_ref FROM room_block", String.class)).isEqualTo("repair");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log", Integer.class)).isZero();
    }

    @Test void req_x_006_claimRejectsUnboundedOrWrongSourceAndDoesNotFreezeUpstreamFaults() throws Exception {
        assertThat(claim("unbounded", block("M2_APPROVAL", "unbounded", null, null))
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(claim("wrong", block("M3_MAINTENANCE", "wrong", FROM, TO))
                .getResponse().getStatus()).isEqualTo(400);
        HTTP.seatsStatus = 503;
        String body = block("M2_APPROVAL", "recover", FROM, TO);
        assertThat(claim("recover", body).getResponse().getStatus()).isEqualTo(503);
        HTTP.seatsStatus = 200;
        assertThat(claim("recover", body).getResponse().getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_claim_conflict_receipt", Integer.class)).isZero();
    }

    @Test void req_x_006_legacyBlockCannotReverseRejectedClaim() throws Exception {
        reservation(FROM, TO);
        String body = block("M2_APPROVAL", "cannot-reverse", FROM, TO);
        assertThat(claim("cannot-reverse", body).getResponse().getStatus()).isEqualTo(409);
        jdbc.update("UPDATE seat_reservation SET status='CANCELLED'");
        var result = mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body)
                .header("Authorization", "Bearer " + HTTP.token("200", 300))
                .header("X-Caller-Service", "m2-room")
                .header("Idempotency-Key", "M2_APPROVAL:cannot-reverse:block")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("ROOM_TIME_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log", Integer.class)).isZero();
    }
}
