package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.time.*;
import java.util.*;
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
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** G1-16: actual security, HTTP dependencies and committed PostgreSQL transactions. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class ReservationCreationHttpTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final KeyPair KEY=keyPair();
    private static final String FROM="2026-10-23T14:00:00+08:00", TO="2026-10-23T16:00:00+08:00";
    private static volatile Object maxHours=4;
    private static volatile int configStatus=200,spaceStatus=200,checkinMinutes=15;
    private static volatile boolean active=true;
    private static volatile String windows="[]",visibility="DEPARTMENT";
    private static volatile int department=12;
    private static volatile String configBearer,configCaller,configTrace;
    private static final HttpServer UPSTREAM=upstream();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    private String bearer;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        String base="http://localhost:"+UPSTREAM.getAddress().getPort();
        p.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",()->base+"/jwks");
        p.add("m1.d-space.base-url",()->base+"/api/d/space/v1");
        p.add("m1.d-identity.base-url",()->base+"/api/d/identity/v1");
    }
    @AfterAll static void stop() { UPSTREAM.stop(0); }
    @BeforeEach void prepare() throws Exception {
        jdbc.update("DELETE FROM seat_state_change_log"); jdbc.update("DELETE FROM seat_reservation");
        jdbc.update("DELETE FROM room_block");
        // The red stage has no idempotency migration yet.
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('reservation_creation') IS NOT NULL",Boolean.class)))
            jdbc.update("DELETE FROM reservation_creation");
        maxHours=4; configStatus=200; spaceStatus=200; checkinMinutes=15; active=true; department=12;
        visibility="DEPARTMENT"; windows="[{\"from\":\"08:00\",\"to\":\"22:00\"}]";
        configBearer=null; configCaller=null; configTrace=null; bearer=token("12",List.of("SEAT_BOOK"),300);
    }
    private String body(long seat,String from,String to) throws Exception {
        return JSON.writeValueAsString(Map.of("seatId",seat,"timeFrom",from,"timeTo",to));
    }
    private ResultActions create(String key,String payload) throws Exception {
        var request=post("/api/m1/v1/reservations").contentType("application/json").content(payload)
                .header("Authorization","Bearer "+bearer).header("X-Request-Id","booking-test");
        if(key!=null) request.header("Idempotency-Key",key);
        return mvc.perform(request);
    }
    @Test void req_m1_003_immediateIsUnavailableOutsideTestProfile() throws Exception {
        mvc.perform(get("/api/m1/v1/reservations:immediate").header("Authorization","Bearer "+bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(post("/api/m1/v1/reservations:immediate")
                .header("Authorization","Bearer "+bearer).header("Idempotency-Key","unavailable")
                .contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("seatId",101,"durationHours",1))))
                .andExpect(status().isNotFound());
        assertThat(count("seat_reservation")).isZero();
    }

    @Test void req_m1_003_createPersistsBookingAndSourceLogAtomically() throws Exception {
        String response=create("create",body(101,FROM,TO)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.seatId").value(101)).andExpect(jsonPath("$.roomId").value(7))
                .andExpect(jsonPath("$.roomName").value("自习室")).andExpect(jsonPath("$.seatNo").value("A01"))
                .andExpect(jsonPath("$.powerSocketType").value("FIXED"))
                .andExpect(jsonPath("$.status").value("RESERVED"))
                .andExpect(header().string("X-Request-Id","booking-test"))
                .andExpect(header().string("X-Service-Version",startsWith("m1-seat/")))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var n=JSON.readTree(response);
        assertThat(Instant.parse(n.path("timeFrom").asText())).isEqualTo(OffsetDateTime.parse(FROM).toInstant());
        assertThat(Instant.parse(n.path("checkinDeadline").asText())).isEqualTo(Instant.parse("2026-10-23T06:15:00Z"));
        assertThat(jdbc.queryForObject("SELECT user_id FROM seat_reservation",Long.class)).isEqualTo(12);
        assertThat(jdbc.queryForMap("SELECT source,source_ref,to_status FROM seat_state_change_log"))
                .containsEntry("source","M1_SELF").containsEntry("source_ref",n.path("reservationId").asText())
                .containsEntry("to_status","RESERVED");
        assertThat(configBearer).isEqualTo("Bearer "+bearer);
        assertThat(configCaller).isEqualTo("m1-seat"); assertThat(configTrace).isEqualTo("booking-test");
    }
    @Test void req_m1_003_wholeHourIncludesSecondsNanosAndIntegerDuration() throws Exception {
        for(String start:List.of("2026-10-23T14:30:00+08:00","2026-10-23T14:00:01+08:00",
                "2026-10-23T14:00:00.000000001+08:00"))
            create(UUID.randomUUID().toString(),body(101,start,TO)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BOOKING_NOT_ON_HOUR"));
        create("fraction",body(101,FROM,"2026-10-23T15:30:00+08:00")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BOOKING_NOT_ON_HOUR"));
        assertThat(count("seat_reservation")).isZero();
    }
    @Test void req_m1_003_maxFourHoursAndLiveChangeToThree() throws Exception {
        create("four",body(101,FROM,"2026-10-23T18:00:00+08:00")).andExpect(status().isCreated());
        create("five",body(102,FROM,"2026-10-23T19:00:00+08:00")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BOOKING_DURATION_EXCEEDED"));
        maxHours=3;
        create("changed",body(102,FROM,"2026-10-23T18:00:00+08:00")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BOOKING_DURATION_EXCEEDED"));
        checkinMinutes=20;
        create("three",body(102,FROM,"2026-10-23T17:00:00+08:00")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.checkinDeadline").value("2026-10-23T06:20:00Z"));
        assertThat(count("seat_reservation")).isEqualTo(2);
    }
    @Test void req_m1_003_invalidConfigAndOutageRejectWithoutWrites() throws Exception {
        for(Object value:List.of(0,-1,"4",4.5)) {
            maxHours=value;
            create(UUID.randomUUID().toString(),body(101,FROM,TO)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        }
        maxHours=4;
        for(int status:List.of(404,403,500)) {
            configStatus=status;
            create("outage-"+status,body(101,FROM,TO)).andExpect(status().isServiceUnavailable());
        }
        assertThat(count("seat_reservation")).isZero(); assertThat(count("seat_state_change_log")).isZero();
    }
    @Test void req_m1_003_basicInvalidRequestsAndIdentityNeverWrite() throws Exception {
        for(String payload:List.of("{}","{",body(0,FROM,TO),body(101,TO,FROM),body(101,FROM,FROM)))
            create("bad",payload).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        create(null,body(101,FROM,TO)).andExpect(status().isBadRequest());
        create(" ",body(101,FROM,TO)).andExpect(status().isBadRequest());
        create("x".repeat(129),body(101,FROM,TO)).andExpect(status().isBadRequest());
        bearer=token("12",List.of(),300);
        create("permission",body(101,FROM,TO)).andExpect(status().isForbidden());
        bearer=token("12",List.of("SEAT_BOOK"),-600);
        create("expired",body(101,FROM,TO)).andExpect(status().isUnauthorized());
        assertThat(count("seat_reservation")).isZero();
    }
    @Test void req_m1_003_idempotencyReplaysSnapshotEvenWhenUpstreamsFail() throws Exception {
        String payload=body(101,FROM,TO);
        String first=create("same",payload).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        configStatus=500; spaceStatus=500;
        String second=create("same",payload).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(second)).isEqualTo(JSON.readTree(first));
        create("same",body(102,FROM,TO)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
        assertThat(count("seat_reservation")).isOne(); assertThat(count("seat_state_change_log")).isOne();
    }
    @Test void req_m1_003_sameKeyIsIsolatedByAuthenticatedUser() throws Exception {
        create("shared",body(101,FROM,TO)).andExpect(status().isCreated());
        bearer=token("13",List.of("SEAT_BOOK"),300);
        create("shared",body(102,FROM,TO)).andExpect(status().isCreated());
        assertThat(jdbc.queryForList("SELECT user_id FROM seat_reservation ORDER BY user_id",Long.class))
                .containsExactly(12L,13L);
    }
    @Test void req_m1_004_openWindowsAndBothBlockSourcesPreserveReasons() throws Exception {
        windows="[{\"from\":\"08:00\",\"to\":\"15:00\"},{\"from\":\"15:30\",\"to\":\"22:00\"}]";
        create("outside",body(101,FROM,TO)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_OUT_OF_OPEN_WINDOW"));
        windows="[{\"from\":\"08:00\",\"to\":\"22:00\"}]";
        for(String source:List.of("M2_APPROVAL","M3_MAINTENANCE")) {
            jdbc.update("INSERT INTO room_block(room_id,source,source_ref) VALUES (7,?,?)",source,"ref-7");
            create(source,body(101,FROM,TO)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("SEAT_BLOCKED_BY_ROOM"))
                    .andExpect(jsonPath("$.details.blockSource").value(source))
                    .andExpect(jsonPath("$.details.sourceRef").value("ref-7"));
            jdbc.update("UPDATE room_block SET status='RELEASED'");
        }
        assertThat(count("seat_reservation")).isZero();
    }
    @Test void req_m1_004_touchingIntervalsAllowedOverlappingRejected() throws Exception {
        create("first",body(101,FROM,TO)).andExpect(status().isCreated());
        create("overlap",body(101,"2026-10-23T15:00:00+08:00","2026-10-23T17:00:00+08:00"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SEAT_ALREADY_TAKEN"));
        create("touch",body(101,TO,"2026-10-23T17:00:00+08:00")).andExpect(status().isCreated());
        assertThat(count("seat_reservation")).isEqualTo(2);
    }
    @Test void req_m1_004_masterDataAndDepartmentVisibilityAreEnforced() throws Exception {
        active=false;
        create("stopped",body(101,FROM,TO)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_NOT_AVAILABLE"));
        active=true; department=13;
        create("other",body(101,FROM,TO)).andExpect(status().isForbidden());
        visibility="CAMPUS";
        create("campus",body(101,FROM,TO)).andExpect(status().isCreated());
        spaceStatus=404;
        create("missing",body(102,FROM,TO)).andExpect(status().isNotFound());
        spaceStatus=500;
        create("space-failure",body(102,FROM,TO)).andExpect(status().isServiceUnavailable());
    }
    @Test void req_m1_003_sameInstantWithUtcOffsetAndOneHourBoundary() throws Exception {
        create("utc",body(101,"2026-10-23T06:00:00Z","2026-10-23T07:00:00Z"))
                .andExpect(status().isCreated());
        create("same-instant",body(101,FROM,"2026-10-23T15:00:00+08:00"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SEAT_ALREADY_TAKEN"));
    }
    @Test void req_m1_004_concurrentOverlapsHaveExactlyOneWinner() throws Exception {
        assertThat(concurrent("one","two")).containsExactlyInAnyOrder(201,409);
        assertThat(count("seat_reservation")).isOne(); assertThat(count("seat_state_change_log")).isOne();
    }
    @Test void req_m1_003_concurrentIdempotencyHasOneSideEffect() throws Exception {
        assertThat(concurrent("same","same")).containsExactly(201,201);
        assertThat(count("seat_reservation")).isOne(); assertThat(count("seat_state_change_log")).isOne();
    }
    @Test void req_m1_003_closedDayAndCrossDayAreRejected() throws Exception {
        windows="[]";
        create("closed",body(101,FROM,TO)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_OUT_OF_OPEN_WINDOW"));
        windows="[{\"from\":\"00:00\",\"to\":\"24:00\"}]";
        create("cross-day",body(101,"2026-10-23T23:00:00+08:00","2026-10-24T01:00:00+08:00"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SEAT_OUT_OF_OPEN_WINDOW"));
        create("midnight-end",body(101,"2026-10-23T23:00:00+08:00","2026-10-24T00:00:00+08:00"))
                .andExpect(status().isCreated());
    }
    @Test void req_m1_003_historySourceMustBeOwnedAndMatchSeatAndDuration() throws Exception {
        String first=create("original",body(101,FROM,TO)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id=JSON.readTree(first).path("reservationId").asLong();
        String next=body(101,TO,"2026-10-23T18:00:00+08:00");
        String reuse=next.substring(0,next.length()-1)+",\"reuseFromReservationId\":"+id+"}";
        bearer=token("13",List.of("SEAT_BOOK"),300);
        create("foreign-history",reuse).andExpect(status().isNotFound());
        bearer=token("12",List.of("SEAT_BOOK"),300);
        String mismatch=body(102,TO,"2026-10-23T18:00:00+08:00");
        create("mismatch",mismatch.substring(0,mismatch.length()-1)+",\"reuseFromReservationId\":"+id+"}")
                .andExpect(status().isNotFound());
        create("reuse",reuse).andExpect(status().isCreated());
        assertThat(count("seat_reservation")).isEqualTo(2);
    }
    @Test void req_p_022_idempotentMigrationPreservesSuccessfulReceipt() throws Exception {
        String payload=body(101,FROM,TO);
        String first=create("migration",payload).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>)connection->{
            var resource=new org.springframework.core.io.ClassPathResource("db/migration/V2__reservation_creation_receipts.sql");
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,resource);
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,resource);
            return null;
        });
        String replay=create("migration",payload).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(replay)).isEqualTo(JSON.readTree(first));
        assertThat(count("reservation_creation")).isOne(); assertThat(count("seat_reservation")).isOne();
    }
    @Test void req_m1_004_inactiveMasterDataTakesPriorityOverBrokenOpeningWindows() throws Exception {
        active=false; windows="invalid-upstream-json";
        create("inactive-priority",body(101,FROM,TO)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_NOT_AVAILABLE"));
        assertThat(count("seat_reservation")).isZero();
    }
    private List<Integer> concurrent(String a,String b) throws Exception {
        var pool=Executors.newFixedThreadPool(2); var start=new CountDownLatch(1);
        String payload=body(101,FROM,TO);
        try {
            List<Future<Integer>> futures=new ArrayList<>();
            for(String key:List.of(a,b)) futures.add(pool.submit(()->{
                start.await(); return create(key,payload).andReturn().getResponse().getStatus();
            }));
            start.countDown(); List<Integer> result=new ArrayList<>();
            for(var f:futures) result.add(f.get(30,TimeUnit.SECONDS));
            return result;
        } finally { pool.shutdownNow(); }
    }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class); }
    private static KeyPair keyPair() {
        try { var g=KeyPairGenerator.getInstance("RSA"); g.initialize(2048); return g.generateKeyPair(); }
        catch(Exception e) { throw new IllegalStateException(e); }
    }
    private static String b64(byte[] v) { return Base64.getUrlEncoder().withoutPadding().encodeToString(v); }
    private static String unsigned(BigInteger v) {
        byte[] b=v.toByteArray(); return b64(b[0]==0?Arrays.copyOfRange(b,1,b.length):b);
    }
    private static String token(String user,List<String> permissions,int lifetime) throws Exception {
        long now=Clock.systemUTC().instant().getEpochSecond();
        String input=b64(JSON.writeValueAsBytes(Map.of("alg","RS256","kid","booking-test")))+"."
                +b64(JSON.writeValueAsBytes(Map.of("sub",user,"departmentId",12,"permissions",permissions,
                        "iat",now,"exp",now+lifetime)));
        Signature s=Signature.getInstance("SHA256withRSA"); s.initSign(KEY.getPrivate());
        s.update(input.getBytes(StandardCharsets.US_ASCII)); return input+"."+b64(s.sign());
    }
    private static HttpServer upstream() {
        try {
            var server=HttpServer.create(new InetSocketAddress("localhost",0),0);
            server.createContext("/",e->{
                String path=e.getRequestURI().getPath(),body; int code=200;
                if(path.equals("/jwks")) {
                    var k=(RSAPublicKey)KEY.getPublic();
                    body=JSON.writeValueAsString(Map.of("keys",List.of(Map.of("kty","RSA","kid","booking-test",
                            "alg","RS256","use","sig","n",unsigned(k.getModulus()),"e",unsigned(k.getPublicExponent())))));
                } else if(path.contains("/configs/")) {
                    code=configStatus; String key=path.substring(path.lastIndexOf('/')+1);
                    Object value=key.equals("m1.booking.max-hours")?maxHours:checkinMinutes;
                    configBearer=e.getRequestHeaders().getFirst("Authorization");
                    configCaller=e.getRequestHeaders().getFirst("X-Caller-Service");
                    configTrace=e.getRequestHeaders().getFirst("X-Request-Id");
                    body=JSON.writeValueAsString(Map.of("key",key,"value",value,"version",1,
                            "updatedAt","2026-10-23T00:00:00Z","updatedBy",12));
                } else {
                    code=spaceStatus;
                    if(path.contains("/seats")) {
                        long seat=path.endsWith("102")?102:101;
                        body=JSON.writeValueAsString(Map.of("seatId",seat,"roomId",7,"seatNo",seat==101?"A01":"A02",
                                "powerSocketType","FIXED","active",active));
                    } else if(path.endsWith("/open-windows")) {
                        String date=e.getRequestURI().getQuery().replace("date=","");
                        body="{\"roomId\":7,\"date\":\""+date+"\",\"available\":"+!windows.equals("[]")+",\"windows\":"+windows+",\"exceptionReason\":null}";
                    } else body=JSON.writeValueAsString(Map.of("roomId",7,"name","自习室","location","3号楼",
                            "departmentId",department,"visibility",visibility,"floor",2,"capacity",60,"active",active));
                }
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(code,bytes.length);
                try(var out=e.getResponseBody()) { out.write(bytes); }
            }); server.start(); return server;
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
}
