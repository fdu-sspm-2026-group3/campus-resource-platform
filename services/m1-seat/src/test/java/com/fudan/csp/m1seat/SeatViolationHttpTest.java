package com.fudan.csp.m1seat;

import com.fudan.csp.m1seat.application.SeatExpiryWorker;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes={M1SeatApplication.class,CheckinHttpTest.TimeConfig.class})
@AutoConfigureMockMvc
@Testcontainers
class SeatViolationHttpTest {
    private static final String VIOLATIONS="/api/m1/v1/violations";
    private static final String READ_ALL="SEAT_VIOLATION_READ_ALL";
    private static final String RELEASE="SEAT_VIOLATION_RELEASE";
    private static final ReminderFixture IDENTITY=new ReminderFixture();
    private static final RoomBlockFixture SPACE=new RoomBlockFixture();
    private static volatile CountDownLatch atSeat, resumeSeat;
    static {
        SPACE.server.createContext("/api/d/space/v1/seats/101",exchange->{
            var gate=atSeat;
            if(gate!=null) {
                gate.countDown();
                try {
                    if(!resumeSeat.await(10,TimeUnit.SECONDS)) throw new java.io.IOException("Seat fixture timed out");
                } catch(InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new java.io.IOException(e);
                }
            }
            byte[] bytes=JSON.writeValueAsBytes(seat(101,true));
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(SPACE.seatsStatus,bytes.length);
            try(var output=exchange.getResponseBody()) {output.write(bytes);}
        });
    }
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        IDENTITY.properties(p);
        p.add("m1.d-space.base-url",()->"http://localhost:"+SPACE.server.getAddress().getPort()+"/api/d/space/v1");
    }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired CheckinHttpTest.MovingClock clock;
    @Autowired SeatExpiryWorker expiry;
    @BeforeEach void reset() { clear(jdbc); IDENTITY.resetReminder(); SPACE.reset(); clock.time.set(NOW); atSeat=null; }
    @AfterAll static void close() { SPACE.close(); IDENTITY.close(); }

    @Test void req_m1_008_studentScopeUsesSignedPermissionAndSnapshots() throws Exception {
        long own=violation(900,101,NOW,true), other=violation(901,101,NOW,true);
        SPACE.roomStatus=500; SPACE.seatsStatus=500;
        query("900",List.of("SEAT_BOOK"),null,0,20).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].violationId").value(own))
                .andExpect(jsonPath("$.items[0].userId").value(900))
                .andExpect(jsonPath("$.items[0].roomName").value("旧教室"))
                .andExpect(jsonPath("$.items[0].seatNo").value("旧101"))
                .andExpect(jsonPath("$.items[0].reason").value("CHECKIN_TIMEOUT"))
                .andExpect(jsonPath("$.items[0].occurredAt").value(NOW.toString()));
        query("900",List.of("SEAT_BOOK"),"900",0,20).andExpect(status().isOk());
        query("900",List.of("SEAT_BOOK"),"901",0,20).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        query("901",List.of("SEAT_STATE_HISTORY_READ"),null,0,20).andExpect(status().isForbidden());
        query("invalid",List.of(READ_ALL),null,0,20).andExpect(status().isForbidden());
        mvc.perform(get(VIOLATIONS).header("X-User-Id","900")).andExpect(status().isUnauthorized());
        assertThat(other).isNotEqualTo(own);
        assertThat(SPACE.calls.get()).isZero();
    }

    @Test void req_m1_008_adminPaginationAndExplicitFilter() throws Exception {
        long older=violation(900,101,NOW.minusSeconds(1),true);
        long first=violation(901,101,NOW,true), second=violation(900,101,NOW,true);
        query("999",List.of(READ_ALL),null,0,2).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2)).andExpect(jsonPath("$.items[0].violationId").value(second))
                .andExpect(jsonPath("$.items[1].violationId").value(first));
        query("999",List.of(READ_ALL),null,1,2).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].violationId").value(older));
        query("999",List.of(READ_ALL),"901",0,20).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].violationId").value(first));
        query("999",List.of(READ_ALL),null,Integer.MAX_VALUE,2).andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.total").value(3));
        query("999",List.of(READ_ALL),"0",0,20).andExpect(status().isBadRequest());
        query("999",List.of(READ_ALL),null,-1,20).andExpect(status().isBadRequest());
        query("999",List.of(READ_ALL),null,0,101).andExpect(status().isBadRequest());
    }

    @Test void req_m1_008_legacyRowsUseRealNamesOrReportUpstreamFailure() throws Exception {
        violation(900,101,NOW,false);
        query("900",List.of("SEAT_BOOK"),null,0,20).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].roomName").value("自习室"))
                .andExpect(jsonPath("$.items[0].seatNo").value("A101"));
        SPACE.roomStatus=404;
        query("900",List.of("SEAT_BOOK"),null,0,20).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
    }

    @Test void req_m1_008_thirdViolationBlocksOnlyNewBookingsAndReplaysExistingReceipt() throws Exception {
        violation(900,101,NOW.minusSeconds(2),true);
        violation(900,101,NOW.minusSeconds(1),true);
        String original=booking("original").andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        violation(900,101,NOW,true);
        SPACE.roomStatus=500; SPACE.seatsStatus=500;
        denied(booking("new"),NOW.plus(7,ChronoUnit.DAYS));
        IDENTITY.configStatus=500;
        assertThat(booking("original").andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation WHERE status='RESERVED'",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reminder",Long.class)).isEqualTo(2);
    }

    @Test void req_m1_008_reopensAtExactEndAndStartsANewCount() throws Exception {
        var trigger=NOW.minus(7,ChronoUnit.DAYS).plusSeconds(1);
        violation(900,101,trigger.minusSeconds(2),true);
        violation(900,101,trigger.minusSeconds(1),true);
        violation(900,101,trigger,true);
        violation(900,101,NOW.minusSeconds(5),true);
        denied(booking("before"),NOW.plusSeconds(1));
        clock.time.set(NOW.plusSeconds(1));
        violation(900,101,NOW.plusSeconds(1),true);
        violation(900,101,NOW.plusSeconds(1),true);
        booking("reopened").andExpect(status().isCreated());
        violation(900,101,NOW.plusSeconds(1),true);
        denied(booking("second-cycle"),NOW.plusSeconds(1).plus(7,ChronoUnit.DAYS));
    }

    @Test void req_m1_008_liveParametersAndFailClosedOnInvalidBanDuration() throws Exception {
        violation(900,101,NOW.minus(2,ChronoUnit.DAYS),true);
        IDENTITY.violationLimit=1;
        denied(booking("limit-change"),NOW.plus(5,ChronoUnit.DAYS));
        IDENTITY.banDays=0;
        booking("invalid").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        IDENTITY.banDays=1;
        booking("duration-change").andExpect(status().isCreated());
    }

    @Test void req_m1_008_adminReleasePreservesHistoryAndStartsNewCycle() throws Exception {
        long trigger=restrict();
        restriction("900",List.of("SEAT_BOOK"),"900").andExpect(status().isOk())
                .andExpect(jsonPath("$.restriction.triggerViolationId").value(trigger));
        restriction("901",List.of("SEAT_BOOK"),"900").andExpect(status().isForbidden());
        denied(booking("before-release"),NOW.plus(7,ChronoUnit.DAYS));
        String result=release("999",List.of(RELEASE),900,trigger,"release","现场情况已核实")
                .andExpect(status().isOk()).andExpect(jsonPath("$.triggerViolationId").value(trigger))
                .andReturn().getResponse().getContentAsString();
        assertThat(release("999",List.of(RELEASE),900,trigger,"release","现场情况已核实")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).isEqualTo(result);
        release("999",List.of(RELEASE),901,trigger,"release","现场情况已核实").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        release("999",List.of(RELEASE),900,trigger,"release","另一原因").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        query("900",List.of("SEAT_BOOK"),null,0,20).andExpect(jsonPath("$.total").value(3));
        restriction("999",List.of(READ_ALL),"900").andExpect(status().isOk())
                .andExpect(jsonPath("$.restriction").isEmpty());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM room_block_audit_outbox
                WHERE payload->>'action'='SEAT_VIOLATION_RESTRICTION_RELEASED'
                  AND payload->>'actorId'='999' AND payload->>'resourceId'='900'
                  AND payload->'after'->>'reason'='现场情况已核实'
                """,Long.class)).isEqualTo(1);
        booking("after-release").andExpect(status().isCreated());
        violation(900,101,NOW,true);
        violation(900,101,NOW,true);
        restriction("900",List.of("SEAT_BOOK"),"900").andExpect(jsonPath("$.restriction").isEmpty());
        long next=violation(900,101,NOW,true);
        restriction("900",List.of("SEAT_BOOK"),"900").andExpect(jsonPath("$.restriction.triggerViolationId").value(next));
        release("999",List.of(RELEASE),900,trigger,"stale","旧页面").andExpect(status().isConflict());
        denied(booking("new-cycle"),NOW.plus(7,ChronoUnit.DAYS));
    }

    @Test void req_m1_008_releaseRechecksPermissionAndFailsClosed() throws Exception {
        long trigger=restrict();
        release("900",List.of("SEAT_BOOK"),900,trigger,"student","普通用户").andExpect(status().isForbidden());
        release("999",List.of(READ_ALL),900,trigger,"readonly","只读管理员").andExpect(status().isForbidden());
        IDENTITY.serviceAllowed=false;
        release("999",List.of(RELEASE),900,trigger,"revoked","权限撤回").andExpect(status().isForbidden());
        IDENTITY.serviceAllowed=true; IDENTITY.authorizationStatus=500;
        release("999",List.of(RELEASE),900,trigger,"offline","身份不可用").andExpect(status().isServiceUnavailable());
        IDENTITY.authorizationStatus=200;
        release("999",List.of(RELEASE),900,trigger,"empty","  ").andExpect(status().isBadRequest());
        denied(booking("still-restricted"),NOW.plus(7,ChronoUnit.DAYS));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox",Long.class)).isZero();
    }

    private long restrict() throws Exception {
        violation(900,101,NOW.minusSeconds(2),true);
        violation(900,101,NOW.minusSeconds(1),true);
        return violation(900,101,NOW,true);
    }

    private ResultActions restriction(String actor,List<String> permissions,String user) throws Exception {
        return mvc.perform(get(VIOLATIONS+"/restriction").param("userId",user)
                .header("Authorization","Bearer "+IDENTITY.token(actor,300,permissions)));
    }

    private ResultActions release(String actor,List<String> permissions,long user,long trigger,String key,String reason) throws Exception {
        return mvc.perform(post(VIOLATIONS+"/restrictions/"+user+":release")
                .header("Authorization","Bearer "+IDENTITY.token(actor,300,permissions))
                .header("Idempotency-Key",key).contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("triggerViolationId",trigger,"reason",reason))));
    }

    @Test void req_m1_008_creationRechecksViolationsWrittenDuringUpstreamRead() throws Exception {
        violation(900,101,NOW.minusSeconds(2),true);
        violation(900,101,NOW.minusSeconds(1),true);
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                +"VALUES (101,7,900,?,?,'RESERVED')",Timestamp.from(NOW.minusSeconds(7200)),Timestamp.from(NOW.minusSeconds(3600)));
        atSeat=new CountDownLatch(1); resumeSeat=new CountDownLatch(1);
        var pool=Executors.newSingleThreadExecutor();
        try {
            var creating=pool.submit(()->booking("concurrent"));
            assertThat(atSeat.await(5,TimeUnit.SECONDS)).isTrue();
            expiry.runOnce();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_violation WHERE user_id=900",Long.class)).isEqualTo(3);
            resumeSeat.countDown();
            denied(creating.get(10,TimeUnit.SECONDS),NOW.plus(7,ChronoUnit.DAYS));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM seat_reservation WHERE status='RESERVED'",Long.class)).isZero();
        } finally { resumeSeat.countDown(); pool.shutdownNow(); }
    }

    private ResultActions query(String user,List<String> permissions,String filter,int page,int size) throws Exception {
        var req=get(VIOLATIONS).header("Authorization","Bearer "+IDENTITY.token(user,300,permissions))
                .param("page",String.valueOf(page)).param("size",String.valueOf(size));
        if(filter!=null) req.param("userId",filter);
        return mvc.perform(req);
    }
    private ResultActions booking(String key) throws Exception {
        return mvc.perform(post("/api/m1/v1/reservations").header("Authorization","Bearer "+IDENTITY.token("900",300))
                .header("Idempotency-Key",key).contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("seatId",101,"timeFrom",FROM,"timeTo",TO))));
    }
    private void denied(ResultActions result,Instant end) throws Exception {
        result.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SEAT_VIOLATION_LIMIT_REACHED"))
                .andExpect(jsonPath("$.details.suspendedUntil").value(end.toString()));
    }
    private long violation(long user,long seat,Instant occurred,boolean receipt) throws Exception {
        long id=jdbc.queryForObject("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) "
                +"VALUES (?,7,?,?,?,'VIOLATED') RETURNING id",Long.class,seat,user,Timestamp.from(occurred.minusSeconds(900)),
                Timestamp.from(occurred.plusSeconds(2700)));
        if(receipt) jdbc.update("INSERT INTO reservation_creation(user_id,idempotency_key,request_hash,response) "
                +"VALUES (?,?,?,CAST(? AS jsonb))",user,"fixture-"+id,"unused",
                JSON.writeValueAsString(Map.of("reservationId",id,"roomName","旧教室","seatNo","旧"+seat)));
        return jdbc.queryForObject("INSERT INTO seat_violation(reservation_id,user_id,room_id,seat_id,reason,occurred_at) "
                +"VALUES (?,?,7,?,'CHECKIN_TIMEOUT',?) RETURNING id",Long.class,id,user,seat,Timestamp.from(occurred));
    }
}
