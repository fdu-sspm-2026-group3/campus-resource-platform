package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.application.SeatExpiryWorker;
import com.fudan.csp.m1seat.infrastructure.RoomBlockAuditDispatcher;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2
        .jwt.JwtDecoder;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers @Import(CheckinHttpTest.TimeConfig.class)
class ReservationAuditHttpTest {
    static final ReservationAuditFixture HTTP=new ReservationAuditFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) throws Exception {
        HTTP.properties(p);
        String digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(CheckinHttpTest.DEVICE.getBytes()));
        p.add("m1.checkin.device-hashes",()->"{\"7\":\""+digest+"\"}");
    }
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired CheckinHttpTest.MovingClock clock;
    @Autowired RoomBlockAuditDispatcher dispatcher;
    @Autowired SeatExpiryWorker expiry;
    @Autowired com.fudan.csp.m1seat.application.ReservationCreationService creation;
    @Autowired JwtDecoder decoder;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    @AfterAll static void stop(@Autowired RoomBlockAuditDispatcher dispatcher) {dispatcher.stop(); HTTP.close();}
    @BeforeEach void resetState() {clear(jdbc); HTTP.resetAudit(); clock.time.set(NOW.minusSeconds(3600));}
    record Reply(int status,JsonNode body) {}
    Reply call(String path,String method,Object body,String key,String trace,String bearer) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/m1/v1"+path))
                .timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+bearer)
                .header("Content-Type","application/json");
        if(key!=null) request.header("Idempotency-Key",key);
        if(trace!=null) request.header("X-Request-Id",trace);
        request.method(method,body==null?HttpRequest.BodyPublishers.noBody():
                HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response=CLIENT.send(request.build(),HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(),JSON.readTree(response.body()));
    }
    Reply create(String key,String trace) throws Exception {
        return call("/reservations","POST",Map.of("seatId",101,"timeFrom",NOW.toString(),
                "timeTo",NOW.plusSeconds(3600).toString()),key,trace,HTTP.token("900",100000));
    }
    long booking(String key) throws Exception {
        Reply created=create(key,UUID.randomUUID().toString()); assertThat(created.status()).isEqualTo(201);
        return created.body().path("reservationId").asLong();
    }
    Reply cancel(long id,String key,String trace,String user) throws Exception {
        return call("/reservations/"+id+":cancel","POST",null,key,trace,HTTP.token(user,100000));
    }
    String code() throws Exception {
        Reply result=call("/rooms/7/checkin-code","GET",null,null,null,CheckinHttpTest.DEVICE);
        assertThat(result.status()).isEqualTo(200); return result.body().path("code").asText();
    }
    Reply check(long id,String code,String key,String trace) throws Exception {
        return call("/checkins","POST",Map.of("reservationId",id,"code",code),key,trace,HTTP.token("900",100000));
    }
    int count(String table) {return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class);}
    JsonNode event(long id,String suffix) throws Exception {
        String key="m1-seat:reservation:"+id+":"+suffix;
        var rows=jdbc.queryForList("SELECT payload::text FROM room_block_audit_outbox WHERE event_id=?",String.class,key);
        assertThat(rows).hasSize(1); return JSON.readTree(rows.get(0));
    }
    void expected(long id,String suffix,String action,String before,String after,String trace,boolean system) throws Exception {
        JsonNode event=event(id,suffix);
        assertThat(event.path("service").asText()).isEqualTo("m1-seat");
        assertThat(event.path("resourceType").asText()).isEqualTo("SEAT_RESERVATION");
        assertThat(event.path("resourceId").asText()).isEqualTo(""+id);
        assertThat(event.path("action").asText()).isEqualTo("SEAT_RESERVATION_"+action);
        assertThat(event.path("actorType").asText()).isEqualTo(system?"SYSTEM":"USER");
        if(system) assertThat(event.path("actorId").isNull()).isTrue();
        else assertThat(event.path("actorId").asLong()).isEqualTo(900);
        if(trace!=null) assertThat(event.path("requestId").asText()).isEqualTo(trace);
        assertThat(UUID.fromString(event.path("requestId").asText()).toString()).isEqualTo(event.path("requestId").asText());
        assertThat(event.path("before")).isEqualTo(JSON.valueToTree(before==null?Map.of():Map.of("status",before)));
        assertThat(event.path("after").path("status").asText()).isEqualTo(after);
        assertThat(event.path("after").path("source").asText()).isEqualTo("M1_SELF");
        assertThat(ReservationAuditFixture.fieldNames(event.path("after"))).containsExactlyInAnyOrderElementsOf(
                system?Set.of("status","source","reason"):Set.of("status","source"));
        assertThat(event.toString()).doesNotContain("fixture",HTTP.serviceToken,CheckinHttpTest.DEVICE,
                "roomName","seatNo","password","phone","code");
    }
    @Test void req_m1_012_createCancelCheckinAndNewKeysHaveOnlyEffectiveAuditEvents() throws Exception {
        String createTrace=UUID.randomUUID().toString(),cancelTrace=UUID.randomUUID().toString();
        Reply first=create("create",createTrace); assertThat(first.status()).isEqualTo(201);
        long id=first.body().path("reservationId").asLong();
        assertThat(create("create",UUID.randomUUID().toString()).body()).isEqualTo(first.body());
        expected(id,"created","CREATED",null,"RESERVED",createTrace,false);
        assertThat(cancel(id,"cancel",cancelTrace,"900").status()).isEqualTo(200);
        assertThat(cancel(id,"cancel",UUID.randomUUID().toString(),"900").status()).isEqualTo(200);
        assertThat(cancel(id,"cancel-again",UUID.randomUUID().toString(),"900").status()).isEqualTo(200);
        expected(id,"cancelled","CANCELLED","RESERVED","CANCELLED",cancelTrace,false);
        long second=booking("second"); clock.time.set(NOW.plusNanos(999));
        String code=code(),checkTrace=UUID.randomUUID().toString();
        assertThat(check(second,code,"check",checkTrace).status()).isEqualTo(200);
        assertThat(check(second,code,"check",UUID.randomUUID().toString()).status()).isEqualTo(200);
        assertThat(check(second,code,"check-again",UUID.randomUUID().toString()).status()).isEqualTo(200);
        expected(second,"checked-in","CHECKED_IN","RESERVED","CHECKED_IN",checkTrace,false);
        assertThat(cancel(second,"after-check",cancelTrace,"900").status()).isEqualTo(200);
        expected(second,"cancelled","CANCELLED","CHECKED_IN","CANCELLED",cancelTrace,false);
        assertThat(count("room_block_audit_outbox")).isEqualTo(5);
        dispatcher.dispatch(); assertThat(HTTP.accepted).hasSize(5);
        assertThat(HTTP.deliveries).allSatisfy(d->assertThat(d.bearer()).isEqualTo("Bearer "+HTTP.serviceToken));
    }
    @Test void req_m1_006_expiryCommitsSystemNullActorViolationAndReminderStopExactlyOnce() throws Exception {
        long id=booking("expire"); clock.time.set(NOW.plusSeconds(900)); expiry.runOnce(); expiry.runOnce();
        expected(id,"violated","VIOLATED","RESERVED","VIOLATED",null,true);
        assertThat(event(id,"violated").path("after").path("reason").asText()).isEqualTo("CHECKIN_TIMEOUT");
        assertThat(count("seat_violation")).isOne(); assertThat(count("seat_violation_outbox")).isOne();
        assertThat(count("room_block_audit_outbox")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reminder WHERE state='SUPPRESSED' AND NOT dispatch_started",Integer.class)).isEqualTo(2);
        dispatcher.dispatch(); assertThat(HTTP.accepted).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox WHERE status='SENT'",Integer.class)).isEqualTo(2);
    }
    void rejectAudit(String action) {
        jdbc.execute("ALTER TABLE room_block_audit_outbox ADD CONSTRAINT test_reject_audit CHECK (payload->>'action'<>'"+action+"')");
    }
    void restoreAudit() {jdbc.execute("ALTER TABLE room_block_audit_outbox DROP CONSTRAINT test_reject_audit");}
    @Test void req_m1_012_auditInsertFailureRollsBackCreateReceiptLogsAndReminders() throws Exception {
        rejectAudit("SEAT_RESERVATION_CREATED");
        try {
            assertThat(create("atomic",UUID.randomUUID().toString()).status()).isEqualTo(500);
            for(String table:List.of("seat_reservation","reservation_creation","seat_state_change_log","seat_reminder","room_block_audit_outbox"))
                assertThat(count(table)).as(table).isZero();
        } finally {restoreAudit();}
        assertThat(create("atomic",UUID.randomUUID().toString()).status()).isEqualTo(201);
    }
    @Test void req_m1_012_auditInsertFailureRollsBackCancelAndCheckinReceipts() throws Exception {
        long id=booking("atomic-change"); rejectAudit("SEAT_RESERVATION_CANCELLED");
        try {
            assertThat(cancel(id,"cancel",UUID.randomUUID().toString(),"900").status()).isEqualTo(500);
            assertThat(count("reservation_cancel_receipt")).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation",String.class)).isEqualTo("RESERVED");
        } finally {restoreAudit();}
        clock.time.set(NOW); String code=code(); rejectAudit("SEAT_RESERVATION_CHECKED_IN");
        try {
            assertThat(check(id,code,"check",UUID.randomUUID().toString()).status()).isEqualTo(500);
            assertThat(count("seat_checkin_receipt")).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation",String.class)).isEqualTo("RESERVED");
            assertThat(count("seat_state_change_log")).isOne();
        } finally {restoreAudit();}
    }
    @Test void req_m1_006_auditInsertFailureRollsBackExpiryAndNotification() throws Exception {
        booking("atomic-expiry"); clock.time.set(NOW.plusSeconds(900)); rejectAudit("SEAT_RESERVATION_VIOLATED");
        try {
            assertThatThrownBy(expiry::runOnce).isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation",String.class)).isEqualTo("RESERVED");
            assertThat(count("seat_violation")).isZero(); assertThat(count("seat_violation_outbox")).isZero();
            assertThat(count("seat_state_change_log")).isOne();
        } finally {restoreAudit();}
        expiry.runOnce(); assertThat(count("seat_violation")).isOne();
    }
    @Test void req_d_004_currentServiceDenialOutageAndLostSocketReplyKeepOriginalPayload() throws Exception {
        long id=booking("durable"); JsonNode original=event(id,"created");
        HTTP.currentServiceAllowed=false; dispatcher.dispatch();
        assertThat(HTTP.accepted).isEmpty(); assertThat(HTTP.deliveries).hasSize(1);
        HTTP.currentServiceAllowed=true; HTTP.auditStatus=503; clock.time.set(clock.instant().plusSeconds(31));
        dispatcher.dispatch(); assertThat(HTTP.accepted).isEmpty(); assertThat(HTTP.deliveries).hasSize(4);
        HTTP.auditStatus=202; HTTP.loseReply=true; clock.time.set(clock.instant().plusSeconds(31));
        dispatcher.dispatch(); assertThat(HTTP.accepted).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status FROM room_block_audit_outbox",String.class)).isEqualTo("PENDING");
        HTTP.loseReply=false; clock.time.set(clock.instant().plusSeconds(31)); dispatcher.dispatch();
        assertThat(jdbc.queryForObject("SELECT status FROM room_block_audit_outbox",String.class)).isEqualTo("SENT");
        assertThat(HTTP.deliveries).allSatisfy(d->assertThat(d.body()).isEqualTo(original));
        assertThat(HTTP.accepted.values()).containsExactly(original);
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation",String.class)).isEqualTo("RESERVED");
    }
    @Test void req_m1_012_rejectedOwnerAndInvalidCheckinDoNotCreateAuditEvents() throws Exception {
        long id=booking("owner"); int before=count("room_block_audit_outbox");
        assertThat(cancel(id,"wrong",UUID.randomUUID().toString(),"901").status()).isEqualTo(404);
        clock.time.set(NOW); assertThat(check(id,"invalid","bad",UUID.randomUUID().toString()).status()).isEqualTo(409);
        assertThat(count("room_block_audit_outbox")).isEqualTo(before);
    }
    @Test void req_m1_012_concurrentSameCreateAndDifferentCancelCheckinKeysDoNotDuplicateAudit() throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        try {
            var start=new CountDownLatch(1);
            List<Future<Reply>> created=new ArrayList<>();
            for(int i=0;i<2;i++) created.add(pool.submit(()->{start.await(); return create("parallel",UUID.randomUUID().toString());}));
            start.countDown(); var first=created.get(0).get(15,TimeUnit.SECONDS);
            assertThat(first.status()).isEqualTo(201);
            assertThat(created.get(1).get(15,TimeUnit.SECONDS).body()).isEqualTo(first.body());
            long id=first.body().path("reservationId").asLong();
            List<Future<Reply>> cancelled=new ArrayList<>();
            for(String key:List.of("cancel-a","cancel-b"))
                cancelled.add(pool.submit(()->cancel(id,key,UUID.randomUUID().toString(),"900")));
            for(var future:cancelled) assertThat(future.get(15,TimeUnit.SECONDS).status()).isEqualTo(200);
            long second=booking("after-cancel"); clock.time.set(NOW); String code=code();
            List<Future<Reply>> checked=new ArrayList<>();
            for(String key:List.of("check-a","check-b"))
                checked.add(pool.submit(()->check(second,code,key,UUID.randomUUID().toString())));
            for(var future:checked) assertThat(future.get(15,TimeUnit.SECONDS).status()).isEqualTo(200);
            assertThat(count("room_block_audit_outbox")).isEqualTo(4);
            assertThat(count("seat_state_change_log")).isEqualTo(4);
            assertThat(count("reservation_cancel_receipt")).isEqualTo(2);
            assertThat(count("seat_checkin_receipt")).isEqualTo(2);
        } finally {pool.shutdownNow();}
    }
    @Test void req_m1_006_concurrentSweepProducesOnlyOneSystemEventAndOriginalTrace() throws Exception {
        long id=booking("parallel-expiry"); clock.time.set(NOW.plusSeconds(900));
        var pool=Executors.newFixedThreadPool(2);
        try {
            var start=new CountDownLatch(1); List<Future<?>> futures=new ArrayList<>();
            for(int i=0;i<2;i++) futures.add(pool.submit(()->{start.await(); expiry.runOnce(); return null;}));
            start.countDown(); for(var future:futures) future.get(15,TimeUnit.SECONDS);
            JsonNode original=event(id,"violated"); expiry.runOnce();
            assertThat(event(id,"violated")).isEqualTo(original);
            assertThat(count("seat_violation")).isOne();
            assertThat(count("room_block_audit_outbox")).isEqualTo(2);
        } finally {pool.shutdownNow();}
    }
    @Test void req_d_004_uncommittedAuditCannotReachSocketAndRollbackRemovesBusiness() throws Exception {
        var jwt=decoder.decode(HTTP.token("900",100000)); var transaction=new org.springframework.transaction.support.TransactionTemplate(manager);
        var pool=Executors.newSingleThreadExecutor();
        try {
            transaction.executeWithoutResult(status->{
                creation.create(new com.fudan.csp.m1seat.domain.ReservationCommand(101,NOW,NOW.plusSeconds(3600),null),
                        "rollback",jwt,UUID.randomUUID().toString());
                assertThat(count("room_block_audit_outbox")).isOne();
                try {pool.submit(dispatcher::dispatch).get(5,TimeUnit.SECONDS);}
                catch(Exception e) {throw new IllegalStateException(e);}
                assertThat(HTTP.deliveries).isEmpty(); status.setRollbackOnly();
            });
            assertThat(count("seat_reservation")).isZero(); assertThat(count("reservation_creation")).isZero();
            assertThat(count("seat_state_change_log")).isZero(); assertThat(count("seat_reminder")).isZero();
            assertThat(count("room_block_audit_outbox")).isZero();
            assertThat(create("rollback",UUID.randomUUID().toString()).status()).isEqualTo(201);
            dispatcher.dispatch(); assertThat(HTTP.accepted).hasSize(1);
        } finally {pool.shutdownNow();}
    }
    @Test void req_d_004_legacyRequestTraceMapsToStableUuidAndNewTraceDoesNotRewriteEvent() throws Exception {
        String legacy="original-booking-trace";
        Reply first=create("legacy-trace",legacy); assertThat(first.status()).isEqualTo(201);
        long id=first.body().path("reservationId").asLong();
        String canonical=UUID.nameUUIDFromBytes(legacy.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        expected(id,"created","CREATED",null,"RESERVED",canonical,false);
        JsonNode original=event(id,"created"); create("legacy-trace","different-request-trace");
        assertThat(event(id,"created")).isEqualTo(original); dispatcher.dispatch();
        assertThat(HTTP.deliveries).singleElement().satisfies(delivery->assertThat(delivery.trace()).isEqualTo(canonical));
    }
    @Test void req_x_001_originalRoomBlockSystemEventAlsoMeetsExactNullableActorContract() throws Exception {
        var payload=JSON.readTree(block("M3_MAINTENANCE","shared-audit",null,null));
        var response=CLIENT.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/m1/v1/room-blocks:block"))
                .timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+HTTP.token("300",100000))
                .header("X-Caller-Service","m3-ticket").header("Idempotency-Key","M3_MAINTENANCE:shared-audit:block")
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        dispatcher.dispatch();
        assertThat(HTTP.accepted).hasSize(1);
        assertThat(HTTP.accepted.values()).singleElement().satisfies(event->{
            assertThat(event.path("actorType").asText()).isEqualTo("SYSTEM");
            assertThat(event.has("actorId") && event.path("actorId").isNull()).isTrue();
            assertThat(event.path("resourceType").asText()).isEqualTo("ROOM_BLOCK");
            assertThat(event.path("action").asText()).isEqualTo("ROOM_BLOCKED");
        });
    }
}
