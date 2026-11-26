package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.infrastructure.RoomBlockAuditDispatcher;
import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers @Import(CheckinHttpTest.TimeConfig.class)
class ReservationCompletionHttpTest {
    static final ReservationAuditFixture HTTP=new ReservationAuditFixture();
    static {
        HTTP.server.createContext("/api/d/space/v1/seats/",exchange->{
            long seat=Long.parseLong(exchange.getRequestURI().getPath().substring("/api/d/space/v1/seats/".length()));
            byte[] body=JSON.writeValueAsBytes(RoomBlockFixture.seat(seat,true));
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            try(var output=exchange.getResponseBody()) {output.write(body);}
        });
    }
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
    @Autowired ApplicationContext context;
    @Autowired RoomBlockAuditDispatcher dispatcher;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    @AfterAll static void stop(@Autowired RoomBlockAuditDispatcher dispatcher) {dispatcher.stop(); HTTP.close();}
    @BeforeEach void resetState() {clear(jdbc); HTTP.resetAudit(); clock.time.set(NOW.minusSeconds(3600));}
    record Reply(int status,JsonNode body) {}
    Reply call(String path,String method,Object body,String key,String bearer) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/m1/v1"+path))
                .timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+bearer)
                .header("Content-Type","application/json").header("X-Request-Id",UUID.randomUUID().toString());
        if(key!=null) request.header("Idempotency-Key",key);
        request.method(method,body==null?HttpRequest.BodyPublishers.noBody():
                HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response=CLIENT.send(request.build(),HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(),JSON.readTree(response.body()));
    }
    Reply create(String key,long seat,Instant start) throws Exception {
        return call("/reservations","POST",Map.of("seatId",seat,"timeFrom",start.toString(),
                "timeTo",start.plusSeconds(3600).toString()),key,HTTP.token("900",200000));
    }
    Reply get(long id,String user) throws Exception {
        return call("/reservations/"+id,"GET",null,null,HTTP.token(user,200000));
    }
    Reply check(long id,String code,String key) throws Exception {
        return call("/checkins","POST",Map.of("reservationId",id,"code",code),key,HTTP.token("900",200000));
    }
    String code() throws Exception {
        var response=call("/rooms/7/checkin-code","GET",null,null,CheckinHttpTest.DEVICE);
        assertThat(response.status()).isEqualTo(200); return response.body().path("code").asText();
    }
    long checkedBooking(String key,long seat,Instant start) throws Exception {
        clock.time.set(start.minusSeconds(3600));
        var created=create(key,seat,start); assertThat(created.status()).isEqualTo(201);
        long id=created.body().path("reservationId").asLong();
        clock.time.set(start);
        assertThat(check(id,code(),key+"-check").status()).isEqualTo(200);
        return id;
    }
    void complete() throws Exception {
        // The baseline has no completion task. Run it when present, then assert real persisted behavior.
        if(context.containsBean("reservationCompletionWorker")) {
            var worker=context.getBean("reservationCompletionWorker");
            try {worker.getClass().getMethod("runOnce").invoke(worker);}
            catch(java.lang.reflect.InvocationTargetException e) {
                if(e.getCause() instanceof RuntimeException runtime) throw runtime;
                throw e;
            }
        }
    }
    int count(String table) {return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class);}
    String state(long id) {return jdbc.queryForObject("SELECT status FROM seat_reservation WHERE id=?",String.class,id);}
    JsonNode event(long id) throws Exception {
        var rows=jdbc.queryForList("SELECT payload::text FROM room_block_audit_outbox WHERE event_id=?",
                String.class,"m1-seat:reservation:"+id+":completed");
        assertThat(rows).hasSize(1); return JSON.readTree(rows.get(0));
    }
    Reply metrics() throws Exception {
        return call("/statistics/rooms?from=2026-10-23&to=2026-10-24&roomId=7","GET",null,null,
                HTTP.token("900",200000,List.of("STATISTICS_READ")));
    }
    @Test void req_m1_011_realCreateCheckinEndAndStatisticsProduceCompletionFacts() throws Exception {
        long id=checkedBooking("normal",101,NOW);
        clock.time.set(NOW.plusSeconds(3600).minusNanos(1)); complete();
        assertThat(state(id)).isEqualTo("CHECKED_IN");
        assertThat(metrics().body().path("rooms").get(0).path("completedReservations").asLong()).isZero();
        clock.time.set(NOW.plusSeconds(3600)); complete();
        assertThat(state(id)).isEqualTo("COMPLETED");
        var current=get(id,"900"); assertThat(current.status()).isEqualTo(200);
        assertThat(current.body().path("status").asText()).isEqualTo("COMPLETED");
        assertThat(current.body().path("checkedInAt").asText()).isEqualTo(NOW.toString());
        var statistics=metrics(); assertThat(statistics.status()).isEqualTo(200);
        var room=statistics.body().path("rooms").get(0);
        assertThat(room.path("completedReservations").asLong()).isOne();
        assertThat(room.path("activeSeatCount").asLong()).isEqualTo(2);
        assertThat(room.path("turnoverRate").asDouble()).isEqualTo(0.5);
        assertThat(room.path("reservedSeatHours").asDouble()).isEqualTo(1);
        assertThat(statistics.body().toString()).doesNotContain("userId","checkedInAt");
        assertThat(get(id,"901").status()).isEqualTo(404);
        var history=call("/reservations","GET",null,null,HTTP.token("900",200000));
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.body().path("items").get(0).path("status").asText()).isEqualTo("COMPLETED");
    }
    @Test void req_m1_010_completionHasOneSourceLogAndMinimalSystemAudit() throws Exception {
        long id=checkedBooking("source",101,NOW);
        clock.time.set(NOW.plusSeconds(3600)); complete(); complete();
        JsonNode original=event(id);
        assertThat(original.path("action").asText()).isEqualTo("SEAT_RESERVATION_COMPLETED");
        assertThat(original.path("actorType").asText()).isEqualTo("SYSTEM");
        assertThat(original.has("actorId") && original.path("actorId").isNull()).isTrue();
        assertThat(original.path("before")).isEqualTo(JSON.valueToTree(Map.of("status","CHECKED_IN")));
        assertThat(original.path("after")).isEqualTo(JSON.valueToTree(Map.of("status","COMPLETED","source","M1_SELF")));
        assertThat(original.path("occurredAt").asText()).isEqualTo(clock.instant().toString());
        assertThat(UUID.fromString(original.path("requestId").asText()).toString()).isEqualTo(original.path("requestId").asText());
        assertThat(original.path("resourceType").asText()).isEqualTo("SEAT_RESERVATION");
        assertThat(original.path("resourceId").asText()).isEqualTo(""+id);
        assertThat(original.toString()).doesNotContain("roomName","seatNo","checkedInAt","userId","password",CheckinHttpTest.DEVICE);
        var logs=jdbc.queryForList("SELECT * FROM seat_state_change_log WHERE source_ref=? AND reason='RESERVATION_COMPLETED'",""+id);
        assertThat(logs).singleElement().satisfies(log->{
            assertThat(log.get("from_status")).isEqualTo("CHECKED_IN");
            assertThat(log.get("to_status")).isEqualTo("AVAILABLE");
            assertThat(log.get("source")).isEqualTo("M1_SELF");
            assertThat(log.get("operator")).isEqualTo("system");
        });
        clock.time.set(clock.instant().plusSeconds(60)); complete();
        assertThat(event(id)).isEqualTo(original);
        assertThat(count("seat_violation")).isZero(); assertThat(count("seat_violation_outbox")).isZero();
    }
    @Test void req_m1_011_completionIsLocalAndNeverRemovesOtherRoomSources() throws Exception {
        long id=checkedBooking("blocked",101,NOW);
        for(String source:List.of("M2_APPROVAL","M3_MAINTENANCE")) {
            var request=JSON.readTree(block(source,source,null,null));
            var response=call("/room-blocks:block","POST",request,source+":"+source+":block",
                    HTTP.token(source.equals("M2_APPROVAL")?"200":"300",200000));
            // Use the public writer with its required caller header below.
            assertThat(response.status()).isEqualTo(403);
            var builder=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/m1/v1/room-blocks:block"))
                    .header("Authorization","Bearer "+HTTP.token(source.equals("M2_APPROVAL")?"200":"300",200000))
                    .header("X-Caller-Service",source.equals("M2_APPROVAL")?"m2-room":"m3-ticket")
                    .header("Idempotency-Key",source+":"+source+":block").header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(request.toString()));
            assertThat(CLIENT.send(builder.build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        }
        HTTP.configStatus=503; HTTP.roomStatus=503; HTTP.seatsStatus=503;
        clock.time.set(NOW.plusSeconds(3600)); complete();
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block WHERE status='ACTIVE'",Integer.class)).isEqualTo(2);
        HTTP.configStatus=200; HTTP.roomStatus=200; HTTP.seatsStatus=200;
        var request=create("still-blocked",101,NOW.plusSeconds(3600));
        assertThat(request.status()).isEqualTo(409);
        assertThat(request.body().path("code").asText()).isEqualTo("SEAT_BLOCKED_BY_ROOM");
    }
    @Test void req_m1_011_completionOnlyConvertsCheckedInWithStoredCheckin() throws Exception {
        long id=checkedBooking("eligible",101,NOW);
        var reserved=create("reserved",102,NOW); assertThat(reserved.status()).isEqualTo(201);
        // Legacy malformed CHECKED_IN has no checkedInAt; completion must not invent a check-in.
        long invalid=jdbc.queryForObject("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                +"VALUES (103,7,900,?,?,'CHECKED_IN') RETURNING id",Long.class,Timestamp.from(NOW),Timestamp.from(NOW.plusSeconds(3600)));
        clock.time.set(NOW.plusSeconds(3600)); complete();
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(state(reserved.body().path("reservationId").asLong())).isEqualTo("RESERVED");
        assertThat(state(invalid)).isEqualTo("CHECKED_IN");
        assertThat(count("seat_violation")).isZero();
    }
    @Test void req_m1_009_completionPreservesSuccessfulReceiptsAndRejectsNewTerminalWrites() throws Exception {
        var created=create("receipt",101,NOW); assertThat(created.status()).isEqualTo(201);
        long id=created.body().path("reservationId").asLong(); clock.time.set(NOW); String code=code();
        var checked=check(id,code,"original-check"); assertThat(checked.status()).isEqualTo(200);
        clock.time.set(NOW.plusSeconds(3600)); complete();
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(create("receipt",101,NOW).body()).isEqualTo(created.body());
        assertThat(check(id,code,"original-check").body()).isEqualTo(checked.body());
        assertThat(check(id,code,"new-check").status()).isEqualTo(409);
        assertThat(call("/reservations/"+id+":cancel","POST",null,"new-cancel",HTTP.token("900",200000)).status()).isEqualTo(409);
        assertThat(count("reservation_cancel_receipt")).isZero();
        assertThat(count("seat_checkin_receipt")).isOne();
        assertThat(create("next",101,NOW.plusSeconds(3600)).status()).isEqualTo(201);
        assertThat(state(id)).isEqualTo("COMPLETED");
    }
    @Test void req_d_004_completionAuditFailureRollsBackStatusLogAndCanRetry() throws Exception {
        long id=checkedBooking("atomic",101,NOW); clock.time.set(NOW.plusSeconds(3600));
        jdbc.execute("ALTER TABLE room_block_audit_outbox ADD CONSTRAINT completion_test_fail "
                +"CHECK (payload->>'action'<>'SEAT_RESERVATION_COMPLETED')");
        try {
            assertThatThrownBy(this::complete).isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(state(id)).isEqualTo("CHECKED_IN");
            assertThat(count("seat_state_change_log")).isEqualTo(2);
            assertThat(count("room_block_audit_outbox")).isEqualTo(2);
        } finally {jdbc.execute("ALTER TABLE room_block_audit_outbox DROP CONSTRAINT completion_test_fail");}
        complete(); assertThat(state(id)).isEqualTo("COMPLETED"); event(id);
    }
    @Test void req_m1_011_concurrentCompletionOnlyCommitsOneFactAndOneEvent() throws Exception {
        long id=checkedBooking("concurrent",101,NOW); clock.time.set(NOW.plusSeconds(3600));
        var pool=Executors.newFixedThreadPool(2);
        try {
            var go=new CountDownLatch(1); var futures=new ArrayList<Future<?>>();
            for(int i=0;i<2;i++) futures.add(pool.submit(()->{go.await(); complete(); return null;}));
            go.countDown(); for(var future:futures) future.get(15,TimeUnit.SECONDS);
            assertThat(state(id)).isEqualTo("COMPLETED");
            assertThat(count("seat_state_change_log")).isEqualTo(3);
            assertThat(count("room_block_audit_outbox")).isEqualTo(3);
            event(id);
        } finally {pool.shutdownNow();}
    }
    @Test void req_d_004_completedEventOutageAndLostReplyKeepOriginalKeyPayloadAndTrace() throws Exception {
        long id=checkedBooking("delivery",101,NOW); dispatcher.dispatch();
        assertThat(HTTP.accepted).hasSize(2); HTTP.deliveries.clear();
        clock.time.set(NOW.plusSeconds(3600)); complete(); var original=event(id);
        HTTP.currentServiceAllowed=false; dispatcher.dispatch();
        assertThat(HTTP.deliveries).hasSize(1);
        HTTP.currentServiceAllowed=true; HTTP.auditStatus=503; clock.time.set(clock.instant().plusSeconds(31));
        dispatcher.dispatch(); assertThat(HTTP.deliveries).hasSize(4);
        HTTP.auditStatus=202; HTTP.loseReply=true; clock.time.set(clock.instant().plusSeconds(31)); dispatcher.dispatch();
        assertThat(jdbc.queryForObject("SELECT status FROM room_block_audit_outbox WHERE event_id=?",
                String.class,original.path("eventId").asText())).isEqualTo("PENDING");
        HTTP.loseReply=false; clock.time.set(clock.instant().plusSeconds(31)); dispatcher.dispatch();
        assertThat(jdbc.queryForObject("SELECT status FROM room_block_audit_outbox WHERE event_id=?",
                String.class,original.path("eventId").asText())).isEqualTo("SENT");
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(HTTP.accepted).hasSize(3);
        assertThat(HTTP.deliveries).allSatisfy(delivery->{
            assertThat(delivery.body()).isEqualTo(original);
            assertThat(delivery.key()).isEqualTo(original.path("eventId").asText());
            assertThat(delivery.trace()).isEqualTo(original.path("requestId").asText());
            assertThat(delivery.bearer()).isEqualTo("Bearer "+HTTP.serviceToken);
        });
    }
    @Test void req_m1_011_actualSchedulerRecoversAfterAtomicFailureAndStops() throws Exception {
        long id=checkedBooking("scheduler",101,NOW); clock.time.set(NOW.plusSeconds(3600));
        var worker=context.getBean(com.fudan.csp.m1seat.application.ReservationCompletionWorker.class);
        var scheduler=new com.fudan.csp.m1seat.config.ReservationCompletionScheduling(worker,true,20);
        assertThat(context.getBean(com.fudan.csp.m1seat.config.ReservationCompletionScheduling.class).isRunning()).isFalse();
        jdbc.execute("ALTER TABLE room_block_audit_outbox ADD CONSTRAINT completion_scheduler_fail "
                +"CHECK (payload->>'action'<>'SEAT_RESERVATION_COMPLETED')");
        try {
            scheduler.start();
            Thread.sleep(150);
            assertThat(state(id)).isEqualTo("CHECKED_IN");
            assertThat(count("seat_state_change_log")).isEqualTo(2);
            jdbc.execute("ALTER TABLE room_block_audit_outbox DROP CONSTRAINT completion_scheduler_fail");
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(!state(id).equals("COMPLETED") && System.nanoTime()<deadline) Thread.sleep(20);
            assertThat(state(id)).isEqualTo("COMPLETED"); event(id);
        } finally {
            scheduler.stop();
            jdbc.execute("ALTER TABLE room_block_audit_outbox DROP CONSTRAINT IF EXISTS completion_scheduler_fail");
        }
        assertThat(scheduler.isRunning()).isFalse();
        var disabled=new com.fudan.csp.m1seat.config.ReservationCompletionScheduling(worker,false,20);
        disabled.start(); assertThat(disabled.isRunning()).isFalse(); disabled.stop();
        assertThatThrownBy(()->new com.fudan.csp.m1seat.config.ReservationCompletionScheduling(worker,true,0))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void req_m1_009_cancelAndCompletionRaceHaveExactlyOneTerminalEvent() throws Exception {
        long id=checkedBooking("cancel-race",101,NOW); clock.time.set(NOW.plusSeconds(3600));
        var pool=Executors.newFixedThreadPool(2);
        try {
            var go=new CountDownLatch(1);
            var done=pool.submit(()->{go.await(); complete(); return null;});
            var cancelled=pool.submit(()->{
                go.await();
                return call("/reservations/"+id+":cancel","POST",null,"race-cancel",HTTP.token("900",200000));
            });
            go.countDown(); done.get(15,TimeUnit.SECONDS); var response=cancelled.get(15,TimeUnit.SECONDS);
            assertThat(response.status()).isIn(200,409);
            String expected=response.status()==200?"CANCELLED":"COMPLETED";
            assertThat(state(id)).isEqualTo(expected); complete();
            assertThat(count("seat_state_change_log")).isEqualTo(3);
            assertThat(count("room_block_audit_outbox")).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox "
                    +"WHERE payload->>'action' IN ('SEAT_RESERVATION_CANCELLED','SEAT_RESERVATION_COMPLETED')",Integer.class)).isOne();
            assertThat(state(id)).isEqualTo(expected);
        } finally {pool.shutdownNow();}
    }
    @Test void req_d_004_uncommittedCompletionCannotReachSocketAndRollbackRestoresCheckin() throws Exception {
        long id=checkedBooking("commit-boundary",101,NOW); dispatcher.dispatch(); HTTP.deliveries.clear();
        clock.time.set(NOW.plusSeconds(3600));
        var transaction=new org.springframework.transaction.support.TransactionTemplate(manager);
        var pool=Executors.newSingleThreadExecutor();
        try {
            transaction.executeWithoutResult(status->{
                try {
                    complete(); assertThat(state(id)).isEqualTo("COMPLETED"); event(id);
                    pool.submit(dispatcher::dispatch).get(5,TimeUnit.SECONDS);
                } catch(Exception e) {throw new IllegalStateException(e);}
                assertThat(HTTP.deliveries).isEmpty(); status.setRollbackOnly();
            });
            assertThat(state(id)).isEqualTo("CHECKED_IN");
            assertThat(count("seat_state_change_log")).isEqualTo(2);
            assertThat(count("room_block_audit_outbox")).isEqualTo(2);
            complete(); dispatcher.dispatch();
            assertThat(HTTP.deliveries).hasSize(1);
            assertThat(HTTP.accepted).hasSize(3); assertThat(state(id)).isEqualTo("COMPLETED");
        } finally {pool.shutdownNow();}
    }
    @Test void req_m1_011_overdueBacklogIsBoundedAndOriginalCompletedTimeIsStable() throws Exception {
        for(int i=0;i<101;i++) jdbc.update("INSERT INTO seat_reservation "
                +"(seat_id,room_id,user_id,time_from,time_to,status,checked_in_at) VALUES (?,7,900,?,?,'CHECKED_IN',?)",
                1000+i,Timestamp.from(NOW),Timestamp.from(NOW.plusSeconds(3600)),Timestamp.from(NOW));
        clock.time.set(NOW.plusSeconds(7200)); complete();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation WHERE status='COMPLETED'",Integer.class)).isEqualTo(100);
        assertThat(count("seat_state_change_log")).isEqualTo(100);
        assertThat(count("room_block_audit_outbox")).isEqualTo(100);
        clock.time.set(NOW.plusSeconds(7260)); complete(); complete();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation WHERE status='COMPLETED'",Integer.class)).isEqualTo(101);
        assertThat(count("seat_state_change_log")).isEqualTo(101);
        assertThat(count("room_block_audit_outbox")).isEqualTo(101);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox WHERE payload->>'occurredAt'=?",
                Integer.class,NOW.plusSeconds(7200).toString())).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox WHERE payload->>'occurredAt'=?",
                Integer.class,NOW.plusSeconds(7260).toString())).isOne();
    }
}
