package com.fudan.csp.m1seat;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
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
class ReservationReminderTest {
    static final ReminderFixture HTTP=new ReminderFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) throws Exception {
        HTTP.properties(p); String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(CheckinHttpTest.DEVICE.getBytes()));
        p.add("m1.checkin.device-hashes",()->"{\"7\":\""+hash+"\"}");
    }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationContext context;
    @Autowired CheckinHttpTest.MovingClock clock;
    @AfterAll static void stop() {HTTP.close();}
    @BeforeEach void prepare() {clear(jdbc); HTTP.resetReminder(); clock.time.set(NOW.minusSeconds(3600));}
    ResultActions create(String key,long seat) throws Exception {
        return mvc.perform(post("/api/m1/v1/reservations").header("Authorization","Bearer "+HTTP.token("900",100000))
                .header("Idempotency-Key",key).contentType("application/json").content(JSON.writeValueAsString(
                        Map.of("seatId",seat,"timeFrom",NOW.toString(),"timeTo",NOW.plusSeconds(3600).toString()))));
    }
    long booking(String key) throws Exception {return JSON.readTree(create(key,101).andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).path("reservationId").asLong();}
    ResultActions cancel(long id,String key,String user) throws Exception {
        return mvc.perform(post("/api/m1/v1/reservations/"+id+":cancel").header("Idempotency-Key",key)
                .header("Authorization","Bearer "+HTTP.token(user,100000)));
    }
    void dispatch() throws Exception {context.getBean("reservationReminderDispatcher").getClass().getMethod("runOnce")
            .invoke(context.getBean("reservationReminderDispatcher"));}
    String key(long id,String kind) {return "m1:reservation:"+id+":remind-"+kind;}
    int tasks() {return jdbc.queryForObject("SELECT count(*) FROM seat_reminder",Integer.class);}
    @Test void req_m1_007_creationAtomicallyPlansTwoImmutableRemindersAndReplayDoesNotReschedule() throws Exception {
        long id=booking("new"); assertThat(tasks()).isEqualTo(2);
        String stored=jdbc.queryForObject("SELECT payload::text FROM seat_reminder WHERE reservation_id=? AND kind='BEFORE'",String.class,id);
        HTTP.before=30; HTTP.grace=5; create("new",101).andExpect(status().isCreated()); assertThat(tasks()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT payload::text FROM seat_reminder WHERE reservation_id=? AND kind='BEFORE'",String.class,id)).isEqualTo(stored);
        dispatch(); assertThat(HTTP.bodies).containsKey(key(id,"before")); assertThat(HTTP.bodies).doesNotContainKey(key(id,"grace"));
        var message=HTTP.bodies.get(key(id,"before"));
        assertThat(Instant.parse(message.path("scheduledAt").asText())).isEqualTo(NOW.minusSeconds(900));
        assertThat(message.path("templateCode").asText()).isEqualTo("SEAT_REMIND_BEFORE");
        assertThat(message.path("variables").fieldNames()).toIterable().containsExactlyInAnyOrder("roomName","seatNo","timeFrom","timeTo");
        assertThat(HTTP.notifyBearer).isEqualTo("Bearer fixture-notify-token"); assertThat(HTTP.notifyCaller).isEqualTo("m1-seat");
    }
    @Test void req_m1_007_graceOnlyAtDueAndBeforeCurrentDeadline() throws Exception {
        long id=booking("grace"); dispatch(); clock.time.set(NOW.plusSeconds(599)); dispatch();
        assertThat(HTTP.bodies).doesNotContainKey(key(id,"grace")); clock.time.set(NOW.plusSeconds(600)); dispatch(); dispatch();
        assertThat(HTTP.bodies).hasSize(2); assertThat(HTTP.bodies.get(key(id,"grace")).path("templateCode").asText()).isEqualTo("SEAT_REMIND_GRACE");
    }
    @Test void req_x_008_notificationOutageDoesNotRollbackBookingAndRecovers() throws Exception {
        HTTP.notifyStatus=503; long id=booking("outage"); dispatch(); assertThat(HTTP.bodies).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,id)).isEqualTo("RESERVED");
        HTTP.notifyStatus=202; clock.time.set(clock.instant().plusSeconds(60)); dispatch();
        assertThat(HTTP.bodies).containsKey(key(id,"before"));
    }
    @Test void req_m1_007_acceptanceWithoutAckReplaysWithSameBodyAndAcceptsHttp200() throws Exception {
        long id=booking("lost"); HTTP.loseAck=true; dispatch(); assertThat(HTTP.bodies).hasSize(1);
        var original=HTTP.bodies.get(key(id,"before")); HTTP.loseAck=false; clock.time.set(clock.instant().plusSeconds(60)); dispatch();
        assertThat(HTTP.bodies.get(key(id,"before"))).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT state FROM seat_reminder WHERE reservation_id=? AND kind='BEFORE'",String.class,id)).isEqualTo("ACCEPTED");
    }
    @Test void req_m1_009_cancelOwnBookingIsIdempotentAndDoesNotWaitForNotify() throws Exception {
        long id=booking("cancel"); HTTP.notifyStatus=503;
        String first=cancel(id,"cancel-key","900").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(cancel(id,"cancel-key","900").andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).isEqualTo(first);
        cancel(id,"another-key","900").andExpect(status().isOk()); dispatch(); assertThat(HTTP.bodies).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log WHERE source_ref=? AND reason='USER_CANCELLED'",Integer.class,""+id)).isEqualTo(1);
    }
    @Test void req_x_008_cancelRevokesAlreadyScheduledBeforeReminderAndSuppressesGrace() throws Exception {
        long id=booking("scheduled"); dispatch(); cancel(id,"stop","900").andExpect(status().isOk()); dispatch();
        assertThat(HTTP.states.get(key(id,"before"))).isEqualTo("CANCELLED");
        clock.time.set(NOW.plusSeconds(600)); dispatch(); assertThat(HTTP.bodies).doesNotContainKey(key(id,"grace"));
    }
    @Test void req_x_008_checkinSuppressesUnsentGraceAndRequestsRemoteCancellation() throws Exception {
        long id=booking("check"); dispatch(); clock.time.set(NOW);
        String code=JSON.readTree(mvc.perform(get("/api/m1/v1/rooms/7/checkin-code").header("Authorization","Bearer "+CheckinHttpTest.DEVICE))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("code").asText();
        mvc.perform(post("/api/m1/v1/checkins").header("Authorization","Bearer "+HTTP.token("900",300))
                .header("Idempotency-Key","in").contentType("application/json").content(JSON.writeValueAsString(Map.of("reservationId",id,"code",code))))
                .andExpect(status().isOk()); dispatch(); clock.time.set(NOW.plusSeconds(600)); dispatch();
        assertThat(HTTP.bodies).doesNotContainKey(key(id,"grace")); assertThat(HTTP.states.get(key(id,"before"))).isEqualTo("CANCELLED");
    }
    @Test void req_m1_007_expiredReminderNotRecreatedAfterRecoveryOrShortenedWindow() throws Exception {
        long id=booking("stale"); clock.time.set(NOW.plusSeconds(600)); HTTP.window=5; dispatch();
        assertThat(HTTP.bodies).isEmpty(); assertThat(tasks()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reminder WHERE state='SUPPRESSED'",Integer.class)).isEqualTo(2);
    }
    @Test void req_m1_009_otherUsersPermissionsAndTerminalStatesCannotCancel() throws Exception {
        long id=booking("owner"); cancel(id,"other","901").andExpect(status().isNotFound());
        mvc.perform(post("/api/m1/v1/reservations/"+id+":cancel")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/m1/v1/reservations/"+id+":cancel").header("Authorization","Bearer "+HTTP.token("900",300,List.of())))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE seat_reservation SET status='VIOLATED' WHERE id=?",id); cancel(id,"terminal","900").andExpect(status().isConflict());
    }
    @Test void req_x_008_cancelUnknownAcceptanceReconcilesWithoutPostingNewReminder() throws Exception {
        long id=booking("unknown"); HTTP.loseAck=true; dispatch(); int sent=HTTP.posts.get();
        cancel(id,"cancel","900").andExpect(status().isOk()); HTTP.loseAck=false; clock.time.set(clock.instant().plusSeconds(60)); dispatch();
        assertThat(HTTP.posts.get()).isEqualTo(sent); assertThat(HTTP.states.get(key(id,"before"))).isEqualTo("CANCELLED");
    }
}
