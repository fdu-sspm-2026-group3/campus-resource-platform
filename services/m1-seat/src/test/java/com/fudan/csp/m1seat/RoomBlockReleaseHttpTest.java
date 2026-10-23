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
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(RoomBlockFixture.FixedTime.class)
class RoomBlockReleaseHttpTest {
    static final RoomBlockFixture HTTP=new RoomBlockFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { HTTP.properties(p); }
    @AfterAll static void stop() { HTTP.close(); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @BeforeEach void prepare() { clear(jdbc); HTTP.reset(); }
    private ResultActions call(String operation,String source,String ref,String body) throws Exception {
        return mvc.perform(post("/api/m1/v1/room-blocks:"+operation).contentType("application/json").content(body)
                .header("Authorization","Bearer "+HTTP.token(source.equals("M2_APPROVAL")?"200":"300",300))
                .header("X-Caller-Service",source.equals("M2_APPROVAL")?"m2-room":"m3-ticket")
                .header("Idempotency-Key",source+":"+ref+":"+operation).header("X-Request-Id","release-test"));
    }
    private long blockIt(String source,String ref,String from,String to) throws Exception {
        String result=call("block",source,ref,block(source,ref,from,to)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(result).path("blockId").asLong();
    }
    private ResultActions release(String source,String ref) throws Exception {
        return call("release",source,ref,JSON.writeValueAsString(Map.of("source",source,"sourceRef",ref,"reason","业务结束")));
    }
    private void reservation(long seat,String status,String from,String to) {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) VALUES (?,7,12,?,?,?)",
                seat,OffsetDateTime.parse(from),OffsetDateTime.parse(to),status);
    }
    @Test void req_x_002_releasePreservesActiveBookingAndWritesAccurateSourceLogs() throws Exception {
        blockIt("M3_MAINTENANCE","t1",null,null); reservation(101,"CHECKED_IN",FROM,TO);
        release("M3_MAINTENANCE","t1").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.restoredSeatCount").value(1)).andExpect(jsonPath("$.stillBlockedSeats",contains(101)))
                .andExpect(jsonPath("$.alreadyApplied").value(false));
        assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation",String.class)).isEqualTo("CHECKED_IN");
        assertThat(jdbc.queryForList("SELECT to_status FROM seat_state_change_log WHERE from_status='BLOCKED_BY_MAINTENANCE' ORDER BY seat_id",
                String.class)).containsExactly("CHECKED_IN","AVAILABLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log WHERE source='M3_MAINTENANCE' AND source_ref='t1'",
                Integer.class)).isEqualTo(4);
    }
    @Test void req_x_004_releaseOneSourceDoesNotReleaseTheOther() throws Exception {
        blockIt("M3_MAINTENANCE","m3",null,null); blockIt("M2_APPROVAL","m2",FROM,TO);
        release("M3_MAINTENANCE","m3").andExpect(status().isOk()).andExpect(jsonPath("$.restoredSeatCount").value(0))
                .andExpect(jsonPath("$.stillBlockedSeats",contains(101,102)));
        assertThat(jdbc.queryForObject("SELECT status FROM room_block WHERE source='M2_APPROVAL'",String.class)).isEqualTo("ACTIVE");
        release("M2_APPROVAL","m2").andExpect(status().isOk()).andExpect(jsonPath("$.restoredSeatCount").value(2))
                .andExpect(jsonPath("$.stillBlockedSeats").isEmpty());
    }
    @Test void req_x_004_finiteReleaseUsesOriginalIntervalEvenWhenItIsInTheFuture() throws Exception {
        blockIt("M2_APPROVAL","target","2026-10-23T17:00:00+08:00","2026-10-23T19:00:00+08:00");
        blockIt("M3_MAINTENANCE","other","2026-10-23T18:00:00+08:00","2026-10-23T20:00:00+08:00");
        release("M2_APPROVAL","target").andExpect(status().isOk()).andExpect(jsonPath("$.restoredSeatCount").value(0))
                .andExpect(jsonPath("$.stillBlockedSeats",contains(101,102)));
    }
    @Test void req_x_002_infiniteReleaseUsesCurrentInstantAndHalfOpenReservationBoundaries() throws Exception {
        blockIt("M3_MAINTENANCE","now",null,null);
        blockIt("M2_APPROVAL","future","2026-10-23T17:00:00+08:00","2026-10-23T19:00:00+08:00");
        reservation(101,"RESERVED",FROM,"2026-10-23T15:00:00+08:00");
        reservation(102,"RESERVED","2026-10-23T17:00:00+08:00","2026-10-23T18:00:00+08:00");
        release("M3_MAINTENANCE","now").andExpect(status().isOk()).andExpect(jsonPath("$.stillBlockedSeats").isEmpty())
                .andExpect(jsonPath("$.restoredSeatCount").value(2));
    }
    @Test void req_x_002_releaseReadsCurrentActiveSeatsIncludingNewSeats() throws Exception {
        blockIt("M3_MAINTENANCE","changed",null,null);
        HTTP.seats=List.of(seat(101,true),seat(102,false),seat(104,true));
        reservation(104,"RESERVED",FROM,TO);
        release("M3_MAINTENANCE","changed").andExpect(status().isOk()).andExpect(jsonPath("$.stillBlockedSeats",contains(104)))
                .andExpect(jsonPath("$.restoredSeatCount").value(1));
        assertThat(jdbc.queryForList("SELECT seat_id FROM seat_state_change_log WHERE from_status='BLOCKED_BY_MAINTENANCE' ORDER BY seat_id",
                Long.class)).containsExactly(101L,104L);
    }
    @Test void req_x_006_failedCurrentSeatReadDoesNotReleaseAndSuccessfulReplayNeedsNoUpstream() throws Exception {
        blockIt("M3_MAINTENANCE","retry",null,null); HTTP.seatsStatus=500;
        release("M3_MAINTENANCE","retry").andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT status FROM room_block",String.class)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(2);
        HTTP.seatsStatus=200;
        String first=release("M3_MAINTENANCE","retry").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        HTTP.seatsStatus=500;
        String again=release("M3_MAINTENANCE","retry").andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyApplied").value(true)).andReturn().getResponse().getContentAsString();
        var expected=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(first); expected.put("alreadyApplied",true);
        assertThat(JSON.readTree(again)).isEqualTo(expected);
        call("release","M3_MAINTENANCE","retry",JSON.writeValueAsString(Map.of("source","M3_MAINTENANCE","sourceRef","retry","reason","不同理由")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(4);
    }
    @Test void req_x_004_sourceIsolationAndUnknownReferenceNeverReleaseAnotherBlock() throws Exception {
        blockIt("M3_MAINTENANCE","same-ref",null,null);
        release("M2_APPROVAL","same-ref").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        release("M3_MAINTENANCE","unknown").andExpect(status().isNotFound());
        mvc.perform(post("/api/m1/v1/room-blocks:release").contentType("application/json")
                .content("{\"source\":\"M3_MAINTENANCE\",\"sourceRef\":\"same-ref\",\"reason\":\"fake\"}")
                .header("Authorization","Bearer "+HTTP.token("12",300)).header("X-Caller-Service","m3-ticket")
                .header("Idempotency-Key","M3_MAINTENANCE:same-ref:release")).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT status FROM room_block",String.class)).isEqualTo("ACTIVE");
    }
    @Test void req_x_006_concurrentReleaseHasExactlyOneSetOfSideEffects() throws Exception {
        blockIt("M3_MAINTENANCE","race",null,null);
        var pool=Executors.newFixedThreadPool(2); var start=new CountDownLatch(1);
        try {
            List<Future<Integer>> results=new ArrayList<>();
            for(int i=0;i<2;i++) results.add(pool.submit(()->{ start.await(); return release("M3_MAINTENANCE","race")
                    .andReturn().getResponse().getStatus(); }));
            start.countDown(); for(var result:results) assertThat(result.get(30,TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(4);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox",Integer.class)).isEqualTo(2);
        } finally { pool.shutdownNow(); }
    }
    @Test void req_x_006_lateBlockRetryNeverReactivatesAReleasedLifecycle() throws Exception {
        blockIt("M3_MAINTENANCE","late",null,null); release("M3_MAINTENANCE","late").andExpect(status().isOk());
        call("block","M3_MAINTENANCE","late",block("M3_MAINTENANCE","late",null,null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyApplied").value(true));
        assertThat(jdbc.queryForObject("SELECT status FROM room_block",String.class)).isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(4);
    }
    @Test void req_x_006_requiredNullableTimesAndForgedCallerAreRejectedBeforeMasterData() throws Exception {
        String body=block("M3_MAINTENANCE","required",null,null);
        for(String field:List.of("timeFrom","timeTo"))
            call("block","M3_MAINTENANCE","required",body.replace("\""+field+"\":null,",""))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json").content(body)
                .header("Authorization","Bearer "+HTTP.token("300",300)).header("X-Caller-Service","m2-room")
                .header("Idempotency-Key","M3_MAINTENANCE:required:block")).andExpect(status().isForbidden());
        assertThat(HTTP.calls.get()).isZero();
    }
    @Test void req_p_022_replayingV3PreservesLifecycleReceiptsAndAuditQueue() throws Exception {
        blockIt("M3_MAINTENANCE","migration",null,null); release("M3_MAINTENANCE","migration").andExpect(status().isOk());
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>)connection->{
            var resource=new org.springframework.core.io.ClassPathResource("db/migration/V3__room_block_operations.sql");
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,resource);
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,resource); return null;
        });
        release("M3_MAINTENANCE","migration").andExpect(status().isOk()).andExpect(jsonPath("$.alreadyApplied").value(true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_operation",Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox",Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(4);
    }
    @Test void req_x_001_blockWaitsForBookingRoomLockAndPreservesTheCommittedBooking() throws Exception {
        var pool=Executors.newSingleThreadExecutor();
        var waiting=new java.util.concurrent.atomic.AtomicReference<Future<Long>>();
        try {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx->{
                jdbc.query("SELECT pg_advisory_xact_lock(7102,hashtext('7'))",r->{});
                waiting.set(pool.submit(()->blockIt("M3_MAINTENANCE","serialized",null,null)));
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(4)).until(()->Boolean.TRUE.equals(
                        jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_locks WHERE locktype='advisory' AND classid=7102 AND NOT granted)",Boolean.class)));
                assertThat(waiting.get().isDone()).isFalse();
                try {
                    mvc.perform(post("/api/m1/v1/reservations").contentType("application/json")
                            .content(JSON.writeValueAsString(Map.of("seatId",101,"timeFrom",FROM,"timeTo",TO)))
                            .header("Authorization","Bearer "+HTTP.token("12",300)).header("Idempotency-Key","before-block"))
                            .andExpect(status().isCreated());
                } catch(Exception e) { throw new IllegalStateException(e); }
            });
            assertThat(waiting.get().get(30,TimeUnit.SECONDS)).isPositive();
            assertThat(jdbc.queryForObject("SELECT status FROM seat_reservation",String.class)).isEqualTo("RESERVED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block",Integer.class)).isOne();
        } finally { pool.shutdownNow(); }
    }
    @Test void req_x_006_auditStorageFailureRollsBackReleaseLogsAndReceiptTogether() throws Exception {
        long id=blockIt("M3_MAINTENANCE","atomic",null,null);
        String event="m1-seat:room-block:"+id+":release";
        jdbc.update("INSERT INTO room_block_audit_outbox(event_id,payload) VALUES (?,CAST('{}' AS jsonb))",event);
        release("M3_MAINTENANCE","atomic").andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR")).andExpect(jsonPath("$.message").value("服务内部错误"));
        assertThat(jdbc.queryForObject("SELECT status FROM room_block",String.class)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_state_change_log",Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_operation WHERE operation='release'",Integer.class)).isZero();
        jdbc.update("DELETE FROM room_block_audit_outbox WHERE event_id=?",event);
        release("M3_MAINTENANCE","atomic").andExpect(status().isOk());
    }
}
