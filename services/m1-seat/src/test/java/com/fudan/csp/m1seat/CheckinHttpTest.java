package com.fudan.csp.m1seat;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.*;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("test")
@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(CheckinHttpTest.TimeConfig.class)
class CheckinHttpTest {
    static final RoomBlockFixture HTTP=new RoomBlockFixture();
    static final String DEVICE="a".repeat(64);
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) throws Exception {
        HTTP.properties(p);
        String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(DEVICE.getBytes()));
        p.add("m1.checkin.device-hashes",()->"{\"7\":\""+hash+"\"}");
        p.add("m1.checkin.scheduling-enabled",()->"false");
    }
    @TestConfiguration static class TimeConfig {
        @Bean @Primary MovingClock checkinClock() { return new MovingClock(); }
    }
    static class MovingClock extends Clock {
        final AtomicReference<Instant> time=new AtomicReference<>(NOW);
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return time.get(); }
    }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired MovingClock clock;
    @AfterAll static void stop() { HTTP.close(); }
    @BeforeEach void resetState() { HTTP.reset(); clear(jdbc); clock.time.set(NOW); }
    long reservation(long user,Instant start) {
        return jdbc.queryForObject("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                +"VALUES (101,7,?,?,?,'RESERVED') RETURNING id",Long.class,user,java.sql.Timestamp.from(start),
                java.sql.Timestamp.from(start.plusSeconds(3600)));
    }
    String code() throws Exception {
        return JSON.readTree(mvc.perform(get("/api/m1/v1/rooms/7/checkin-code").header("Authorization","Bearer "+DEVICE))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andReturn().getResponse().getContentAsString()).path("code").asText();
    }
    ResultActions check(long id,String code,String key,String user) throws Exception {
        return mvc.perform(post("/api/m1/v1/checkins").header("Authorization","Bearer "+HTTP.token(user,200000))
                .header("Idempotency-Key",key).contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("reservationId",id,"code",code))));
    }
    private ResultActions immediate(String key, int hours) throws Exception {
        return mvc.perform(post("/api/m1/v1/reservations:immediate")
                .header("Authorization","Bearer "+HTTP.token("900",200000))
                .header("Idempotency-Key",key).contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("seatId",101,"durationHours",hours))));
    }

    @Test void req_m1_003_immediateStartsOffHourAndReplaysOriginalWindow() throws Exception {
        Instant start=NOW.plusSeconds(7*60+24);
        clock.time.set(start);
        mvc.perform(get("/api/m1/v1/reservations:immediate")
                .header("Authorization","Bearer "+HTTP.token("900",200000)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));

        String response=immediate("immediate",1).andExpect(status().isCreated())
                .andExpect(jsonPath("$.timeFrom").value(start.toString()))
                .andExpect(jsonPath("$.timeTo").value(start.plusSeconds(3600).toString()))
                .andExpect(jsonPath("$.checkinDeadline").value(start.plusSeconds(900).toString()))
                .andReturn().getResponse().getContentAsString();
        long id=JSON.readTree(response).path("reservationId").asLong();
        check(id,code(),"immediate-check","900").andExpect(status().isOk());

        clock.time.set(start.plusSeconds(60));
        String replay=immediate("immediate",1).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(replay)).isEqualTo(JSON.readTree(response));
        immediate("immediate",2).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation",Integer.class)).isOne();
    }

    @Test void req_m1_006_immediateRejectsAtTheExactDeadline() throws Exception {
        Instant start=NOW.plusSeconds(11*60);
        clock.time.set(start);
        String response=immediate("deadline",1).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id=JSON.readTree(response).path("reservationId").asLong();
        String dailyCode=code();
        clock.time.set(start.plusSeconds(900));
        check(id,dailyCode,"deadline-check","900").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKIN_WINDOW_EXPIRED"));
    }

    @Test void req_m1_005_deviceBindingAndStudentCannotFetchCode() throws Exception {
        mvc.perform(get("/api/m1/v1/rooms/7/checkin-code")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/m1/v1/rooms/7/checkin-code").header("Authorization","Bearer "+HTTP.token("900",300)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/m1/v1/rooms/8/checkin-code").header("Authorization","Bearer "+DEVICE))
                .andExpect(status().isForbidden());
        String first=code(); assertThat(first).matches("[0-9a-f]{12}"); assertThat(code()).isEqualTo(first);
    }
    @Test void req_m1_005_checkinOnceAndExactReceiptReplay() throws Exception {
        long id=reservation(900,NOW); String c=code();
        String first=check(id,c,"one","900").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CHECKED_IN")).andExpect(jsonPath("$.alreadyApplied").value(false))
                .andReturn().getResponse().getContentAsString();
        assertThat(check(id,c,"one","900").andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).isEqualTo(first);
        check(id,c,"two","900").andExpect(status().isOk()).andExpect(jsonPath("$.alreadyApplied").value(true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log WHERE source_ref=?",Integer.class,""+id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,id)).isEqualTo("CHECKED_IN");
    }
    @Test void req_m1_005_noOtherUsersOrMissingPermission() throws Exception {
        long id=reservation(901,NOW); String c=code();
        check(id,c,"other","900").andExpect(status().isNotFound());
        mvc.perform(post("/api/m1/v1/checkins")).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,id)).isEqualTo("RESERVED");
    }
    @Test void req_m1_005_invalidCodeAndWrongRoomAreDifferent() throws Exception {
        long id=reservation(900,NOW); String c=code();
        check(id,"wrong","invalid","900").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHECKIN_CODE_INVALID"));
        jdbc.update("UPDATE seat_reservation SET room_id=8 WHERE id=?",id);
        check(id,c,"room","900").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHECKIN_CODE_ROOM_MISMATCH"));
    }
    @Test void req_m1_005_midnightRotationInvalidatesOldCode() throws Exception {
        String yesterday=code(); clock.time.set(Instant.parse("2026-10-23T16:00:00Z"));
        String today=code(); assertThat(today).isNotEqualTo(yesterday);
        long id=reservation(900,clock.instant());
        check(id,yesterday,"old","900").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHECKIN_CODE_INVALID"));
        check(id,today,"new","900").andExpect(status().isOk());
    }
    @Test void req_m1_006_halfOpenWindowAndBeforeStart() throws Exception {
        long id=reservation(900,NOW); String c=code();
        clock.time.set(NOW.minusNanos(1)); check(id,c,"early","900").andExpect(status().isConflict());
        clock.time.set(NOW.plusSeconds(900)); check(id,c,"late","900").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKIN_WINDOW_EXPIRED"));
        clock.time.set(NOW.plusSeconds(899)); check(id,c,"last","900").andExpect(status().isOk());
    }
    @Test void req_m1_006_savedDeadlineSurvivesShorterCurrentWindow() throws Exception {
        long id=reservation(900,NOW); String c=code();
        jdbc.update("INSERT INTO reservation_creation(user_id,idempotency_key,request_hash,response) VALUES (900,?,?,CAST(? AS jsonb))",
                "deadline-"+id,"test",JSON.writeValueAsString(Map.of("reservationId",id,"checkinDeadline",NOW.plusSeconds(1200).toString())));
        clock.time.set(NOW.plusSeconds(1000));
        check(id,c,"snapshot","900").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CHECKED_IN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_violation WHERE reservation_id=?",Integer.class,id)).isZero();
    }
    @Test void req_m1_005_sameKeyDifferentBodyRejected() throws Exception {
        long id=reservation(900,NOW); String c=code(); check(id,c,"key","900").andExpect(status().isOk());
        check(id,"changed","key","900").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        check(id,c,"","900").andExpect(status().isBadRequest());
    }
    @Test void req_m1_005_concurrentDifferentKeysOnlyOneEffectiveCheckin() throws Exception {
        long id=reservation(900,NOW); String c=code(); var pool=Executors.newFixedThreadPool(2);
        try {
            var ready=new CountDownLatch(2); var go=new CountDownLatch(1);
            var futures=new ArrayList<Future<String>>();
            for(String key:List.of("a","b")) futures.add(pool.submit(()->{
                ready.countDown(); go.await(); return check(id,c,key,"900").andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
            }));
            assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue(); go.countDown();
            assertThat(futures.stream().map(f->{try {return JSON.readTree(f.get(10,TimeUnit.SECONDS)).path("alreadyApplied").asBoolean();}
                catch(Exception e) {throw new RuntimeException(e);}}).toList()).containsExactlyInAnyOrder(false,true);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }
    @Test void req_m1_005_repeatPreservesFirstTimestampAtDatabasePrecision() throws Exception {
        long id=reservation(900,NOW); String c=code(); clock.time.set(NOW.plusNanos(999));
        String first=JSON.readTree(check(id,c,"precise1","900").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("checkedInAt").asText();
        String repeat=JSON.readTree(check(id,c,"precise2","900").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("checkedInAt").asText();
        assertThat(repeat).isEqualTo(first);
    }
    @Test void req_m1_005_signedJwtWithoutSeatPermissionStillRejected() throws Exception {
        long id=reservation(900,NOW); String c=code();
        mvc.perform(post("/api/m1/v1/checkins").header("Authorization","Bearer "+HTTP.token("900",300,List.of()))
                .header("Idempotency-Key","no-permission").contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("reservationId",id,"code",c))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,id)).isEqualTo("RESERVED");
    }
    @Test void req_m1_005_concurrentScreensReceiveOnePersistedDailyCode() throws Exception {
        var pool=Executors.newFixedThreadPool(4);
        try {
            var futures=new ArrayList<Future<String>>();
            for(int i=0;i<4;i++) futures.add(pool.submit(this::code));
            var values=new HashSet<String>(); for(var f:futures) values.add(f.get(10,TimeUnit.SECONDS));
            assertThat(values).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_checkin_code",Integer.class)).isEqualTo(1);
        } finally {pool.shutdownNow();}
    }
}
