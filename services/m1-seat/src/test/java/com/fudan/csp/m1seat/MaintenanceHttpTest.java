package com.fudan.csp.m1seat;

import com.fudan.csp.m1seat.application.SeatExpiryWorker;
import com.fudan.csp.m1seat.application.MaintenanceWorker;
import java.sql.Timestamp;
import java.time.Instant;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(CheckinHttpTest.TimeConfig.class)
class MaintenanceHttpTest {
    static final ReminderFixture HTTP = new ReminderFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        HTTP.properties(p);
        p.add("m1.checkin.scheduling-enabled", () -> "false");
        p.add("m1.reminder.scheduling-enabled", () -> "false");
        p.add("m1.checkin.config-token", () -> "fixture-token");
    }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired SeatExpiryWorker expiry;
    @Autowired MaintenanceWorker maintenance;
    @Autowired CheckinHttpTest.MovingClock clock;
    @BeforeEach void reset() {
        HTTP.resetReminder(); clock.time.set(NOW);
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('seat_maintenance_notice') IS NOT NULL", Boolean.class)))
            jdbc.update("DELETE FROM seat_maintenance_notice");
        clear(jdbc);
    }
    @AfterAll static void stop() { HTTP.close(); }
    long booking(long seat, Instant from, Instant to, String status) {
        return jdbc.queryForObject("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status,checked_in_at) "
                + "VALUES (?,7,900,?,?,?,?) RETURNING id", Long.class, seat, Timestamp.from(from),
                Timestamp.from(to), status, status.equals("CHECKED_IN") ? Timestamp.from(from) : null);
    }
    ResultActions block(String version, String source, String ref, String from, String to) throws Exception {
        return mvc.perform(post("/api/m1/" + version + "/room-blocks:block")
                .header("Authorization", "Bearer " + HTTP.token(source.equals("M2_APPROVAL") ? "200" : "300", 300))
                .header("X-Caller-Service", source.equals("M2_APPROVAL") ? "m2-room" : "m3-ticket")
                .header("Idempotency-Key", source + ":" + ref + ":block")
                .contentType("application/json").content(RoomBlockFixture.block(source, ref, from, to)));
    }
    @Test void req_x_003_maintenanceCancelsCheckedInAndReservedWithoutViolationAndReplay() throws Exception {
        long one = booking(101, NOW, NOW.plusSeconds(3600), "RESERVED");
        long two = booking(102, NOW, NOW.plusSeconds(3600), "CHECKED_IN");
        block("v2", "M3_MAINTENANCE", "repair", null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelledReservationCount").value(2));
        block("v2", "M3_MAINTENANCE", "repair", null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyApplied").value(true))
                .andExpect(jsonPath("$.cancelledReservationCount").value(2));
        assertThat(jdbc.queryForList("SELECT status FROM seat_reservation ORDER BY id", String.class))
                .containsExactly("CANCELLED", "CANCELLED");
        assertThat(jdbc.queryForObject("SELECT checked_in_at FROM seat_reservation WHERE id=?", Timestamp.class, two).toInstant()).isEqualTo(NOW);
        expiry.runOnce();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_violation", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_maintenance_notice", Integer.class)).isEqualTo(2);
        var audit = JSON.readTree(jdbc.queryForObject("SELECT payload::text FROM room_block_audit_outbox WHERE event_id=?",
                String.class, "m1-seat:reservation:" + one + ":maintenance-cancelled"));
        assertThat(audit.path("actorType").asText()).isEqualTo("SYSTEM");
        assertThat(audit.path("actorId").isNull()).isTrue();
        assertThat(audit.path("after").path("reason").asText()).isEqualTo("ROOM_MAINTENANCE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log WHERE reason='ROOM_MAINTENANCE'", Integer.class)).isEqualTo(2);
    }
    @Test void req_x_005_maintenanceOnlyCancelsOverlappingUnfinishedBookings() throws Exception {
        long overlap = booking(101, NOW, NOW.plusSeconds(3600), "RESERVED");
        long boundary = booking(102, NOW.plusSeconds(3600), NOW.plusSeconds(7200), "RESERVED");
        long past = booking(103, NOW.minusSeconds(3600), NOW, "RESERVED");
        block("v2", "M3_MAINTENANCE", "timed", NOW.toString(), NOW.plusSeconds(3600).toString())
                .andExpect(status().isOk()).andExpect(jsonPath("$.cancelledReservationCount").value(1));
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?", String.class, overlap)).isEqualTo("CANCELLED");
        for (long id : List.of(boundary, past))
            assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?", String.class, id)).isEqualTo("RESERVED");
    }
    @Test void req_x_008_maintenance_preview_is_read_only_and_service_scoped() throws Exception {
        booking(101, NOW, NOW.plusSeconds(3600), "RESERVED");
        booking(102, NOW.minusSeconds(1800), NOW.plusSeconds(1800), "CHECKED_IN");
        booking(103, NOW.minusSeconds(3600), NOW, "RESERVED");
        booking(104, NOW, NOW.plusSeconds(3600), "CANCELLED");
        String path="/api/m1/v2/room-blocks/maintenance-impact";
        mvc.perform(get(path).param("roomId","7").header("X-Caller-Service","m3-ticket")
                .header("Authorization","Bearer "+HTTP.token("300",300))).andExpect(status().isOk())
                .andExpect(jsonPath("$.reservationCount").value(2))
                .andExpect(jsonPath("$.checkedAt").value(NOW.toString()));
        mvc.perform(get(path).param("roomId","7").header("X-Caller-Service","m3-ticket")
                .header("Authorization","Bearer "+HTTP.token("900",300))).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_maintenance_notice",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block",Long.class)).isZero();
    }

    @Test void req_m1_009_maintenance_cancellation_explanation_is_available_to_owner_only() throws Exception {
        long id=booking(101,NOW,NOW.plusSeconds(3600),"RESERVED");
        long ordinary=booking(101,NOW.minusSeconds(3600),NOW,"CANCELLED");
        block("v2","M3_MAINTENANCE","owner-detail",null,null).andExpect(status().isOk());
        String path="/api/m1/v1/reservations/";
        mvc.perform(get(path+id).header("Authorization","Bearer "+HTTP.token("900",300)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.maintenanceCancellation.noViolation").value(true))
                .andExpect(jsonPath("$.maintenanceCancellation.reason").value("业务状态变化"));
        mvc.perform(get(path+ordinary).header("Authorization","Bearer "+HTTP.token("900",300)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.maintenanceCancellation").doesNotExist());
        mvc.perform(get(path+id).header("Authorization","Bearer "+HTTP.token("901",300)))
                .andExpect(status().isNotFound());
    }
    @Test void req_x_006_v1CompatibleAndCrossVersionKeyRejected() throws Exception {
        long id = booking(101, NOW, NOW.plusSeconds(3600), "RESERVED");
        block("v1", "M3_MAINTENANCE", "old", null, null).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?", String.class, id)).isEqualTo("RESERVED");
        block("v2", "M3_MAINTENANCE", "old", null, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        block("v2", "M2_APPROVAL", "approval", null, null).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block", Integer.class)).isEqualTo(1);
    }
    @Test void req_x_003_legacyMaintenanceProtectedByExpiryAndNoDuplicateSideEffects() throws Exception {
        long id = booking(101, NOW, NOW.plusSeconds(3600), "RESERVED");
        block("v1", "M3_MAINTENANCE", "legacy", null, null).andExpect(status().isOk());
        clock.time.set(NOW.plusSeconds(901));
        expiry.runOnce(); expiry.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?", String.class, id)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_violation", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_maintenance_notice", Integer.class)).isEqualTo(1);
    }
    @Test void req_x_008_notificationFailureRollsBackBlockAndCancellation() throws Exception {
        long id = booking(101, NOW, NOW.plusSeconds(3600), "RESERVED");
        // 用真实数据库约束制造意图写入失败，验证整笔事务而非模拟业务层。
        jdbc.execute("ALTER TABLE seat_maintenance_notice ADD CONSTRAINT fixture_reject CHECK (reservation_id < 0)");
        try {
            block("v2", "M3_MAINTENANCE", "failure", null, null).andExpect(status().is5xxServerError());
            assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?", String.class, id)).isEqualTo("RESERVED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox", Integer.class)).isZero();
        } finally { jdbc.execute("ALTER TABLE seat_maintenance_notice DROP CONSTRAINT fixture_reject"); }
    }
    @Test void req_x_008_lostNotifyAcknowledgementRetriesSameBodyAndStopsReminder() throws Exception {
        long id=booking(101,NOW,NOW.plusSeconds(3600),"RESERVED");
        jdbc.update("INSERT INTO seat_reminder(reservation_id,kind,payload,send_at,next_attempt_at) "
                +"VALUES (?,'GRACE','{}'::jsonb,?,?)",id,Timestamp.from(NOW),Timestamp.from(NOW));
        block("v2","M3_MAINTENANCE","delivery",null,null).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT state FROM seat_reminder WHERE reservation_id=?",String.class,id))
                .isEqualTo("SUPPRESSED");
        HTTP.loseAck=true; maintenance.deliver();
        assertThat(jdbc.queryForObject("SELECT status FROM seat_maintenance_notice",String.class)).isEqualTo("PENDING");
        assertThat(HTTP.bodies).hasSize(1);
        var body=HTTP.bodies.values().iterator().next();
        assertThat(body.path("templateCode").asText()).isEqualTo("SEAT_MAINTENANCE_CANCELLED");
        HTTP.loseAck=false; clock.time.set(NOW.plusSeconds(31));
        maintenance.deliver(); maintenance.deliver();
        assertThat(jdbc.queryForObject("SELECT status FROM seat_maintenance_notice",String.class)).isEqualTo("SENT");
        assertThat(HTTP.bodies.values()).containsExactly(body);
        assertThat(HTTP.notifyCaller).isEqualTo("m1-seat");
    }
    @Test void req_x_006_releaseDoesNotReviveCancellationOrRemoveOtherSource() throws Exception {
        long id=booking(101,NOW,NOW.plusSeconds(3600),"RESERVED");
        block("v2","M3_MAINTENANCE","first",null,null).andExpect(status().isOk());
        block("v2","M3_MAINTENANCE","second",null,null).andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelledReservationCount").value(0));
        mvc.perform(post("/api/m1/v1/room-blocks:release")
                .header("Authorization","Bearer "+HTTP.token("300",300))
                .header("X-Caller-Service","m3-ticket").header("Idempotency-Key","M3_MAINTENANCE:first:release")
                .contentType("application/json").content(JSON.writeValueAsString(
                        Map.of("source","M3_MAINTENANCE","sourceRef","first","reason","完成"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.restoredSeatCount").value(0));
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,id)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_maintenance_notice",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block WHERE status='ACTIVE'",Integer.class)).isEqualTo(1);
    }
}
