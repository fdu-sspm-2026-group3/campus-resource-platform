package com.fudan.csp.m1seat;

import java.sql.Timestamp;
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
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(CheckinHttpTest.TimeConfig.class)
class SeatExpiryTest {
    static final RoomBlockFixture HTTP=new RoomBlockFixture();
    static volatile int minutes=15,configStatus=200,notifyStatus=202;
    static final Set<String> accepted=ConcurrentHashMap.newKeySet();
    static volatile Map<String,Object> message;
    static volatile String requestKey,caller,authorization;
    static {
        HTTP.server.createContext("/api/d/identity/v1/configs/",e->{
            byte[] bytes=JSON.writeValueAsBytes(Map.of("key","m1.checkin.window-minutes","value",minutes,"version",1));
            e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(configStatus,bytes.length);
            try(var out=e.getResponseBody()) {out.write(bytes);}
        });
        HTTP.server.createContext("/messages",e->{
            message=JSON.readValue(e.getRequestBody(),Map.class); requestKey=e.getRequestHeaders().getFirst("Idempotency-Key");
            caller=e.getRequestHeaders().getFirst("X-Caller-Service"); authorization=e.getRequestHeaders().getFirst("Authorization");
            if(notifyStatus==202) accepted.add(requestKey);
            byte[] bytes="{}".getBytes(); e.getResponseHeaders().set("Content-Type","application/json");
            e.sendResponseHeaders(notifyStatus,bytes.length); try(var out=e.getResponseBody()) {out.write(bytes);}
        });
    }
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) throws Exception {
        HTTP.properties(p); p.add("m1.checkin.scheduling-enabled",()->"false");
        p.add("m1.checkin.config-token",()->"fixture-config-token");
        p.add("m1.checkin.notify-token",()->"fixture-notify-token");
        p.add("m1.d-notify.base-url",()->"http://localhost:"+HTTP.server.getAddress().getPort());
        String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(CheckinHttpTest.DEVICE.getBytes()));
        p.add("m1.checkin.device-hashes",()->"{\"7\":\""+hash+"\"}");
    }
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired CheckinHttpTest.MovingClock clock;
    @AfterAll static void stop() {HTTP.close();}
    @BeforeEach void resetState() {clear(jdbc); HTTP.reset(); clock.time.set(NOW); minutes=15; configStatus=200; notifyStatus=202; accepted.clear(); message=null;}
    void run(String bean) throws Exception {context.getBean(bean).getClass().getMethod("runOnce").invoke(context.getBean(bean));}
    long reservation(Instant start,String status) {
        return reservation(101,start,status);
    }
    /**
     * V6 的排他约束要求同一座位同一时刻只能有一条 RESERVED/CHECKED_IN。
     * 需要并存多条有效记录的用例必须用不同座位，否则构造的是生产中不可能出现的双预约。
     */
    long reservation(long seat,Instant start,String status) {
        return jdbc.queryForObject("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) VALUES (?,7,900,?,?,?) RETURNING id",
                Long.class,seat,Timestamp.from(start),Timestamp.from(start.plusSeconds(3600)),status);
    }
    String state(long id) {return jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,id);}
    @Test void req_m1_006_savedDeadlineSurvivesCurrentConfigChangesAndOutage() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED");
        jdbc.update("INSERT INTO reservation_creation(user_id,idempotency_key,request_hash,response) VALUES (900,?,?,CAST(? AS jsonb))",
                "expiry-deadline-"+id,"test",JSON.writeValueAsString(Map.of("reservationId",id,"checkinDeadline",NOW.plusSeconds(300).toString())));
        run("seatExpiryWorker");
        assertThat(state(id)).isEqualTo("RESERVED");
        configStatus=503; clock.time.set(NOW.plusSeconds(300));
        run("seatExpiryWorker");
        assertThat(state(id)).isEqualTo("VIOLATED");
        assertThat(count("seat_violation")).isEqualTo(1);
    }
    int count(String table) {return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class);}
    @Test void req_m1_006_invalidSnapshotsDoNotStarveValidDueReservation() throws Exception {
        for (int i=0;i<100;i++) {
            long id=reservation(2000+i,NOW.minusSeconds(7200),"RESERVED");
            jdbc.update("INSERT INTO reservation_creation(user_id,idempotency_key,request_hash,response) VALUES (900,?,'test',CAST(? AS jsonb))",
                    "invalid-deadline-"+id,JSON.writeValueAsString(Map.of("reservationId",id,"checkinDeadline","invalid")));
        }
        long due=reservation(3000,NOW.minusSeconds(3600),"RESERVED");
        run("seatExpiryWorker");
        assertThat(state(due)).isEqualTo("VIOLATED");
        assertThat(count("seat_violation")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation WHERE status='RESERVED'",Integer.class)).isEqualTo(100);
    }
    @Test void req_m1_006_exactDeadlineReleasesAndRecordsExactlyOnceAcrossRestartSweep() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED");
        run("seatExpiryWorker"); run("seatExpiryWorker");
        assertThat(state(id)).isEqualTo("VIOLATED");
        assertThat(count("seat_violation")).isEqualTo(1); assertThat(count("seat_violation_outbox")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT source_ref FROM seat_state_change_log",String.class)).isEqualTo(""+id);
        assertThat(jdbc.queryForObject("SELECT source FROM seat_state_change_log",String.class)).isEqualTo("M1_SELF");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation WHERE status IN ('RESERVED','CHECKED_IN')",Integer.class)).isZero();
    }
    @Test void req_m1_006_doesNotExpireBeforeDeadlineOrCheckedInCancelled() throws Exception {
        long live=reservation(101,NOW.minusSeconds(899),"RESERVED");
        // CHECKED_IN 必须落在另一个座位：与 live 同座位且时段重叠，V6 的排他约束会拒绝，
        // 而这种双预约在应用层本就不可能产生。本用例只关心各状态是否被误处理。
        long checked=reservation(102,NOW.minusSeconds(3600),"CHECKED_IN"),
             cancelled=reservation(103,NOW.minusSeconds(3600),"CANCELLED");
        run("seatExpiryWorker");
        assertThat(state(live)).isEqualTo("RESERVED"); assertThat(state(checked)).isEqualTo("CHECKED_IN");
        assertThat(state(cancelled)).isEqualTo("CANCELLED"); assertThat(count("seat_violation")).isZero();
    }
    @Test void req_m1_006_windowConfigChangesWithoutRestartAndFailureKeepsReservation() throws Exception {
        long id=reservation(NOW.minusSeconds(600),"RESERVED"); configStatus=503;
        run("seatExpiryWorker"); assertThat(state(id)).isEqualTo("RESERVED");
        configStatus=200; minutes=20; run("seatExpiryWorker"); assertThat(state(id)).isEqualTo("RESERVED");
        minutes=10; run("seatExpiryWorker"); assertThat(state(id)).isEqualTo("VIOLATED");
    }
    @Test void req_x_008_notificationFailureDoesNotRollbackAndRecoveryUsesStableKey() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED"); notifyStatus=503;
        run("seatExpiryWorker"); run("seatViolationNotifier");
        assertThat(state(id)).isEqualTo("VIOLATED"); assertThat(accepted).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM seat_violation_outbox",String.class)).isEqualTo("PENDING");
        String key=requestKey; assertThat(key).isEqualTo("m1:reservation:"+id+":violated");
        notifyStatus=202; clock.time.set(NOW.plusSeconds(60)); run("seatViolationNotifier"); run("seatViolationNotifier");
        assertThat(accepted).containsExactly(key); assertThat(requestKey).isEqualTo(key);
        assertThat(caller).isEqualTo("m1-seat"); assertThat(authorization).isEqualTo("Bearer fixture-notify-token");
        assertThat(message.get("bizKey")).isEqualTo(key); assertThat(message.get("templateCode")).isEqualTo("SEAT_VIOLATED");
        assertThat(message.get("channel")).isEqualTo("AUTO");
        assertThat(((Map<?,?>)message.get("variables")).keySet().stream().map(String::valueOf).toList())
                .contains("roomName","seatNo","timeFrom");
        assertThat(jdbc.queryForObject("SELECT status FROM seat_violation_outbox",String.class)).isEqualTo("SENT");
    }
    @Test void req_x_008_lostNotificationReplyRecognizesSuccessfulIdempotentReplay() throws Exception {
        long id = reservation(NOW.minusSeconds(900), "RESERVED");
        notifyStatus = 503;
        run("seatExpiryWorker"); run("seatViolationNotifier");
        assertThat(jdbc.queryForObject("SELECT status FROM seat_violation_outbox", String.class)).isEqualTo("PENDING");
        // D-notify returns 200 for an already accepted business key after an uncertain first response.
        notifyStatus = 200; clock.time.set(NOW.plusSeconds(60));
        run("seatViolationNotifier");
        assertThat(state(id)).isEqualTo("VIOLATED");
        assertThat(requestKey).isEqualTo("m1:reservation:" + id + ":violated");
        assertThat(jdbc.queryForObject("SELECT status FROM seat_violation_outbox", String.class)).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_violation_outbox", Integer.class)).isOne();
    }
    @Test void req_m1_006_concurrentSweepDoesNotDoubleCount() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED"); var pool=Executors.newFixedThreadPool(2);
        try {
            var go=new CountDownLatch(1); var futures=new ArrayList<Future<?>>();
            for(int i=0;i<2;i++) futures.add(pool.submit(()->{go.await(); run("seatExpiryWorker"); return null;}));
            go.countDown(); for(var f:futures) f.get(15,TimeUnit.SECONDS);
            assertThat(state(id)).isEqualTo("VIOLATED"); assertThat(count("seat_violation")).isEqualTo(1);
            assertThat(count("seat_state_change_log")).isEqualTo(1); assertThat(count("seat_violation_outbox")).isEqualTo(1);
        } finally {pool.shutdownNow();}
    }
    @Test void req_m1_006_checkinAndExpiryRaceHasOnlyOneTerminalOutcome() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED");
        String code=JSON.readTree(mvc.perform(get("/api/m1/v1/rooms/7/checkin-code")
                .header("Authorization","Bearer "+CheckinHttpTest.DEVICE)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("code").asText();
        var pool=Executors.newFixedThreadPool(2);
        try {
            var go=new CountDownLatch(1);
            var expiry=pool.submit(()->{go.await(); run("seatExpiryWorker"); return null;});
            var check=pool.submit(()->{go.await(); return mvc.perform(post("/api/m1/v1/checkins")
                    .header("Authorization","Bearer "+HTTP.token("900",300)).header("Idempotency-Key","race")
                    .contentType("application/json").content(JSON.writeValueAsString(Map.of("reservationId",id,"code",code))))
                    .andReturn().getResponse().getStatus();});
            go.countDown(); expiry.get(15,TimeUnit.SECONDS); assertThat(check.get(15,TimeUnit.SECONDS)).isEqualTo(409);
            assertThat(state(id)).isEqualTo("VIOLATED"); assertThat(count("seat_violation")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log WHERE to_status='CHECKED_IN'",Integer.class)).isZero();
        } finally {pool.shutdownNow();}
    }
    @Test void req_m1_006_longWindowStillExpiresAtReservationEnd() throws Exception {
        minutes=120; long id=reservation(NOW.minusSeconds(3600),"RESERVED");
        run("seatExpiryWorker"); assertThat(state(id)).isEqualTo("VIOLATED"); assertThat(count("seat_violation")).isEqualTo(1);
    }
    @Test void req_x_008_storedBookingMetadataSurvivesDspaceOutage() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED");
        jdbc.update("INSERT INTO reservation_creation(user_id,idempotency_key,request_hash,response) VALUES (900,'old','hash',CAST(? AS jsonb))",
                JSON.writeValueAsString(Map.of("reservationId",id,"roomName","原教室名","seatNo","原座位号")));
        HTTP.roomStatus=503; HTTP.seatsStatus=503;
        run("seatExpiryWorker"); run("seatViolationNotifier");
        assertThat(accepted).containsExactly("m1:reservation:"+id+":violated");
        assertThat(((Map<?,?>)message.get("variables")).get("roomName")).isEqualTo("原教室名");
        assertThat(((Map<?,?>)message.get("variables")).get("seatNo")).isEqualTo("原座位号");
    }
    @Test void req_x_008_legacyMetadataOutageKeepsNoticePendingWithoutPreventingRelease() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED"); HTTP.roomStatus=503;
        run("seatExpiryWorker"); run("seatViolationNotifier");
        assertThat(state(id)).isEqualTo("VIOLATED"); assertThat(accepted).isEmpty();
        assertThat(jdbc.queryForObject("SELECT payload IS NULL FROM seat_violation_outbox",Boolean.class)).isTrue();
        HTTP.roomStatus=200; clock.time.set(NOW.plusSeconds(60)); run("seatViolationNotifier");
        assertThat(accepted).containsExactly("m1:reservation:"+id+":violated");
    }
    @Test void req_m1_006_schedulerWorksWithoutUserRequestAndStopsGracefully() throws Exception {
        long id=reservation(NOW.minusSeconds(900),"RESERVED");
        var scheduler=new com.fudan.csp.m1seat.config.SeatLifecycleScheduling(
                context.getBean(com.fudan.csp.m1seat.application.SeatExpiryWorker.class),
                context.getBean(com.fudan.csp.m1seat.infrastructure.SeatViolationNotifier.class),true,20);
        scheduler.start();
        try {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while(!accepted.contains("m1:reservation:"+id+":violated") && System.nanoTime()<deadline) Thread.sleep(20);
            assertThat(state(id)).isEqualTo("VIOLATED"); assertThat(count("seat_violation")).isEqualTo(1);
            assertThat(accepted).containsExactly("m1:reservation:"+id+":violated");
        } finally {scheduler.stop();}
        assertThat(scheduler.isRunning()).isFalse();
    }
}
