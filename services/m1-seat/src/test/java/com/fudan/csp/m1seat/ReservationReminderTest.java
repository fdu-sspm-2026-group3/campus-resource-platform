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
        assertThat(message.path("templateCode").asText()).isEqualTo("SEAT_REMIND_BEFORE_DEADLINE");
        assertThat(message.path("variables").fieldNames()).toIterable().containsExactlyInAnyOrder("roomName","seatNo","timeFrom","timeTo","checkinDeadline");
        assertThat(OffsetDateTime.parse(message.path("variables").path("checkinDeadline").asText()).toInstant())
                .isEqualTo(NOW.plusSeconds(900));
        assertThat(HTTP.notifyBearer).isEqualTo("Bearer fixture-notify-token"); assertThat(HTTP.notifyCaller).isEqualTo("m1-seat");
    }
    @Test void req_m1_007_graceReminderUsesSavedDeadlineAfterConfigShortened() throws Exception {
        HTTP.window=20; long id=booking("stable-grace");
        HTTP.window=5; clock.time.set(NOW.plusSeconds(600)); dispatch();
        assertThat(HTTP.bodies).containsKey(key(id,"grace"));
        assertThat(OffsetDateTime.parse(HTTP.bodies.get(key(id,"grace")).path("variables")
                .path("checkinDeadline").asText()).toInstant()).isEqualTo(NOW.plusSeconds(1200));
    }
    @Test void req_m1_007_graceOnlyAtDueAndBeforeCurrentDeadline() throws Exception {
        long id=booking("grace"); dispatch(); clock.time.set(NOW.plusSeconds(599)); dispatch();
        assertThat(HTTP.bodies).doesNotContainKey(key(id,"grace")); clock.time.set(NOW.plusSeconds(600)); dispatch(); dispatch();
        assertThat(HTTP.bodies).hasSize(2); assertThat(HTTP.bodies.get(key(id,"grace")).path("templateCode").asText()).isEqualTo("SEAT_REMIND_GRACE_DEADLINE");
    }
    @Test void req_m1_007_customDeadlineRemainsOriginalAfterWindowConfigChanges() throws Exception {
        HTTP.window=20; long id=booking("custom-deadline");
        HTTP.window=30; clock.time.set(NOW.plusSeconds(600)); dispatch();
        assertThat(HTTP.bodies.get(key(id,"grace")).path("variables").path("checkinDeadline").isTextual()).isTrue();
        assertThat(OffsetDateTime.parse(HTTP.bodies.get(key(id,"grace")).path("variables")
                .path("checkinDeadline").asText()).toInstant()).isEqualTo(NOW.plusSeconds(1200));
        var replay=JSON.readTree(create("custom-deadline",101).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        assertThat(OffsetDateTime.parse(replay.path("checkinDeadline").asText()).toInstant()).isEqualTo(NOW.plusSeconds(1200));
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
        // 无截止快照的遗留预约继续采用在线配置；新预约由独立用例验证快照。
        long id=booking("stale");
        jdbc.update("UPDATE reservation_creation SET response=response-'checkinDeadline' WHERE response->>'reservationId'=?",String.valueOf(id));
        clock.time.set(NOW.plusSeconds(600)); HTTP.window=5; dispatch();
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
    @Test void req_x_008_deleteFailureKeepsCancellationPendingAndRecovers() throws Exception {
        long id=booking("delete"); dispatch(); HTTP.failDelete=true;
        cancel(id,"stop","900").andExpect(status().isOk()); dispatch();
        assertThat(jdbc.queryForObject("SELECT state FROM seat_reminder WHERE reservation_id=? AND kind='BEFORE'",String.class,id)).isEqualTo("CANCEL_PENDING");
        HTTP.failDelete=false; clock.time.set(clock.instant().plusSeconds(60)); dispatch();
        assertThat(HTTP.states.get(key(id,"before"))).isEqualTo("CANCELLED");
    }
    @Test void req_x_008_unknownUnacceptedAttemptRemainsForReconciliationWithoutCreatingCancelledNotice() throws Exception {
        long id=booking("never-accepted"); HTTP.notifyStatus=503; dispatch(); int sent=HTTP.posts.get();
        cancel(id,"stop","900").andExpect(status().isOk()); HTTP.notifyStatus=202; clock.time.set(clock.instant().plusSeconds(60)); dispatch();
        assertThat(HTTP.posts.get()).isEqualTo(sent); assertThat(HTTP.bodies).isEmpty();
        assertThat(jdbc.queryForObject("SELECT state FROM seat_reminder WHERE reservation_id=? AND kind='BEFORE'",String.class,id)).isEqualTo("CANCEL_PENDING");
    }
    @Test void req_m1_009_sameCancelKeyCannotCancelAnotherBookingAndNewConfigAffectsNewPlan() throws Exception {
        long first=booking("first"); cancel(first,"shared","900").andExpect(status().isOk());
        HTTP.before=20; HTTP.grace=5; long second=booking("second");
        cancel(second,"shared","900").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,second)).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT send_at FROM seat_reminder WHERE reservation_id=? AND kind='GRACE'",java.sql.Timestamp.class,second)
                .toInstant()).isEqualTo(NOW.plusSeconds(300));
    }
    @Test void req_m1_007_concurrentDispatchHasOneRemoteMessagePerKind() throws Exception {
        long id=booking("concurrent"); var pool=Executors.newFixedThreadPool(2);
        try {
            var go=new CountDownLatch(1); var futures=new ArrayList<Future<?>>();
            for(int i=0;i<2;i++) futures.add(pool.submit(()->{go.await(); dispatch(); return null;}));
            go.countDown(); for(var f:futures) f.get(15,TimeUnit.SECONDS);
            assertThat(HTTP.bodies).hasSize(1); assertThat(HTTP.bodies).containsKey(key(id,"before")); assertThat(HTTP.posts.get()).isEqualTo(1);
        } finally {pool.shutdownNow();}
    }
    @Test void req_m1_007_configOutageDefersGraceAndRecoveryDoesNotDuplicate() throws Exception {
        long id=booking("config");
        jdbc.update("UPDATE reservation_creation SET response=response-'checkinDeadline' WHERE response->>'reservationId'=?",String.valueOf(id));
        dispatch(); clock.time.set(NOW.plusSeconds(600)); HTTP.configStatus=503; dispatch();
        assertThat(HTTP.bodies).doesNotContainKey(key(id,"grace"));
        HTTP.configStatus=200; clock.time.set(NOW.plusSeconds(660)); dispatch(); assertThat(HTTP.bodies).hasSize(2);
    }
    @Test void req_x_008_alreadySentIsNotReportedAsRevokedAndFailedRemoteRemainsPending() throws Exception {
        long id=booking("sent"); dispatch(); HTTP.states.put(key(id,"before"),"SENT");
        cancel(id,"stop","900").andExpect(status().isOk()); dispatch();
        assertThat(jdbc.queryForObject("SELECT state FROM seat_reminder WHERE reservation_id=? AND kind='BEFORE'",String.class,id)).isEqualTo("COMPLETED");
        long next=booking("failed"); dispatch(); HTTP.states.put(key(next,"before"),"FAILED");
        cancel(next,"next-stop","900").andExpect(status().isOk()); dispatch();
        assertThat(jdbc.queryForObject("SELECT state FROM seat_reminder WHERE reservation_id=? AND kind='BEFORE'",String.class,next)).isEqualTo("CANCEL_PENDING");
    }
    @Test void req_m1_007_backgroundSchedulerRunsWithoutHttpRequestAndStops() throws Exception {
        long id=booking("background");
        var dispatcher=context.getBean(com.fudan.csp.m1seat.application.ReservationReminderDispatcher.class);
        Class<?> type=Class.forName("com.fudan.csp.m1seat.config.ReservationReminderScheduling");
        Object scheduler=type.getConstructor(com.fudan.csp.m1seat.application.ReservationReminderDispatcher.class,boolean.class,long.class)
                .newInstance(dispatcher,true,20L); type.getMethod("start").invoke(scheduler);
        try {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while(!HTTP.bodies.containsKey(key(id,"before")) && System.nanoTime()<deadline) Thread.sleep(20);
            assertThat(HTTP.bodies).containsKey(key(id,"before"));
        } finally {type.getMethod("stop").invoke(scheduler);}
        assertThat(type.getMethod("isRunning").invoke(scheduler)).isEqualTo(false);
    }
    @Test void req_m1_009_legacyCancelSnapshotReusedAcrossNewKeysDuringDspaceOutage() throws Exception {
        long id=booking("legacy"); jdbc.update("DELETE FROM reservation_creation WHERE response->>'reservationId'=?",""+id);
        String first=cancel(id,"legacy-one","900").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        HTTP.roomStatus=503;
        assertThat(cancel(id,"legacy-two","900").andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).isEqualTo(first);
    }
    @Test void req_m1_009_terminalLegacyBookingReturnsConflictBeforeMetadataLookup() throws Exception {
        long id=booking("terminal-legacy"); jdbc.update("DELETE FROM reservation_creation WHERE response->>'reservationId'=?",""+id);
        jdbc.update("UPDATE seat_reservation SET status='VIOLATED' WHERE id=?",id); HTTP.roomStatus=503;
        cancel(id,"terminal","900").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation_cancel_receipt",Integer.class)).isZero();
    }
}
