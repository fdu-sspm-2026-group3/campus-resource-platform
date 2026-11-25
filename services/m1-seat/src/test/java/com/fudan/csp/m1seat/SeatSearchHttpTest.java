package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** G1-14: real PostgreSQL + HTTP fixture, no mocked search/security/repository. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Transactional
class SeatSearchHttpTest {
    private static final String FROM="2026-10-23T14:00:00+08:00", TO="2026-10-23T16:00:00+08:00";
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final KeyPair KEY=keyPair();
    private static final AtomicInteger CALLS=new AtomicInteger();
    private static volatile Map<String,Object> room;
    private static volatile String windows;
    private static volatile int upstreamStatus;
    private static volatile String forwardedToken, forwardedCaller, forwardedTrace;
    private static final HttpServer UPSTREAM=upstream();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    private String bearer;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        String base="http://localhost:"+UPSTREAM.getAddress().getPort();
        p.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",()->base+"/jwks");
        p.add("m1.d-space.base-url",()->base+"/api/d/space/v1");
    }
    @AfterAll static void shutdown() { UPSTREAM.stop(0); }
    @BeforeEach void prepare() throws Exception {
        room=new HashMap<>(Map.of("roomId",7,"name","自习室","location","3号楼2层","departmentId",12,
                "capacity",60,"active",true,"floor",2,"visibility","DEPARTMENT"));
        windows="[{\"from\":\"08:00\",\"to\":\"22:00\"}]";
        upstreamStatus=200; CALLS.set(0); bearer=token(12,300);
        forwardedToken=null; forwardedCaller=null; forwardedTrace=null;
    }
    private ResultActions search(String query) throws Exception {
        return mvc.perform(get("/api/m1/v1/rooms/7/available-seats"+query)
                .param("from",FROM).param("to",TO).header("Authorization","Bearer "+bearer)
                .header("X-Request-Id","search-test-trace"));
    }
    @Test void req_m1_002_combinedFiltersReturnExactSortedPublicResult() throws Exception {
        search("?powerSocketType=FIXED&floor=2&minCapacity=60").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].seatId",contains(101)))
                .andExpect(jsonPath("$[0].powerSocketType").value("FIXED"))
                .andExpect(jsonPath("$[0].floor").value(2)).andExpect(jsonPath("$[0].roomCapacity").value(60))
                .andExpect(jsonPath("$[0].roomId").value(7)).andExpect(jsonPath("$[0].seatNo").value("A01"))
                .andExpect(jsonPath("$[0].reservations").doesNotExist())
                .andExpect(header().string("X-Request-Id","search-test-trace"))
                .andExpect(header().string("X-Service-Version",startsWith("m1-seat/")));
        assertThat(forwardedToken).isEqualTo("Bearer "+bearer);
        assertThat(forwardedCaller).isEqualTo("m1-seat");
        assertThat(forwardedTrace).isEqualTo("search-test-trace");
    }
    @Test void req_m1_012_allSocketTypesAndOmittedFilterWork() throws Exception {
        search("").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId",contains(101,102,104)));
        search("?powerSocketType=RAIL").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId",contains(102)));
        search("?powerSocketType=NONE").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId",contains(104)));
    }
    @Test void req_m1_002_floorAndCapacityMismatchReturnEmptyArray() throws Exception {
        search("?floor=3").andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(0)));
        search("?minCapacity=61").andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(0)));
    }
    @Test void req_m1_002_realReservationsExcludeReservedAndCheckedInOnly() throws Exception {
        reserve(101,"RESERVED",FROM,TO); reserve(102,"CHECKED_IN",FROM,TO);
        for(String s:List.of("COMPLETED","CANCELLED","VIOLATED")) reserve(104,s,FROM,TO);
        search("").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId",contains(104)));
    }
    @Test void req_m1_002_touchingReservationBoundariesDoNotConflict() throws Exception {
        reserve(101,"RESERVED","2026-10-23T12:00:00+08:00",FROM);
        reserve(102,"RESERVED",TO,"2026-10-23T17:00:00+08:00");
        search("").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId",contains(101,102,104)));
    }
    @Test void req_m1_002_bothRoomBlockSourcesExcludeWholeRoom() throws Exception {
        block("M2_APPROVAL","ACTIVE",FROM,TO);
        search("").andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(0)));
        jdbc.update("UPDATE room_block SET status='RELEASED'");
        block("M3_MAINTENANCE","ACTIVE",null,null);
        search("").andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(0)));
    }
    @Test void req_m1_002_releasedAndNonOverlappingBlocksAreIgnored() throws Exception {
        block("M2_APPROVAL","RELEASED",FROM,TO);
        block("M3_MAINTENANCE","ACTIVE",TO,"2026-10-23T17:00:00+08:00");
        search("").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId",contains(101,102,104)));
    }
    @Test void req_m1_002_stoppedRoomClosedDayAndSplitWindowAreExcluded() throws Exception {
        room.put("active",false);
        search("").andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(0)));
        room.put("active",true); windows="[]";
        search("").andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(0)));
        windows="[{\"from\":\"08:00\",\"to\":\"15:00\"},{\"from\":\"15:30\",\"to\":\"22:00\"}]";
        search("").andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(0)));
    }
    @Test void req_m1_002_campusRoomVisibleButOtherDepartmentRejected() throws Exception {
        room.put("departmentId",13);
        search("").andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        room.put("visibility","CAMPUS");
        search("").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId",contains(101,102,104)));
    }
    @Test void req_m1_001_campusRoomAcceptsNullDepartmentButDepartmentRoomFailsClosed() throws Exception {
        room.put("visibility", "CAMPUS"); room.put("departmentId", null);
        search("").andExpect(status().isOk()).andExpect(jsonPath("$[*].seatId", contains(101,102,104)));
        room.put("visibility", "DEPARTMENT");
        search("").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
    }
    @Test void req_m1_002_unauthenticatedExpiredAndForgedTokensRejectedBeforeUpstream() throws Exception {
        mvc.perform(get("/api/m1/v1/rooms/7/available-seats").param("from",FROM).param("to",TO))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        bearer=token(12,-600); search("").andExpect(status().isUnauthorized());
        bearer=token(12,300)+"corrupt"; search("").andExpect(status().isUnauthorized());
        assertThat(CALLS.get()).isZero();
    }
    @Test void req_m1_002_invalidAndMissingParametersReturnUnified400() throws Exception {
        for(String query:List.of("?floor=0","?minCapacity=0","?powerSocketType=INVALID")) {
            search(query).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                    .andExpect(jsonPath("$.traceId").value("search-test-trace")).andExpect(jsonPath("$.details").isMap());
        }
        mvc.perform(get("/api/m1/v1/rooms/7/available-seats").header("Authorization","Bearer "+bearer))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        mvc.perform(get("/api/m1/v1/rooms/7/available-seats").param("from",TO).param("to",FROM)
                .header("Authorization","Bearer "+bearer)).andExpect(status().isBadRequest());
        assertThat(CALLS.get()).isZero();
    }
    @Test void req_m1_002_upstreamFailuresNeverBecomeAvailableSeats() throws Exception {
        upstreamStatus=500;
        search("").andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        upstreamStatus=404;
        search("").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        upstreamStatus=200; room.remove("floor");
        search("").andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
    }
    private void reserve(long seat,String state,String from,String to) {
        jdbc.update("INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status) VALUES (?,7,12,?,?,?)",
                seat,OffsetDateTime.parse(from),OffsetDateTime.parse(to),state);
    }
    private void block(String source,String state,String from,String to) {
        jdbc.update("INSERT INTO room_block(room_id,source,source_ref,time_from,time_to,status) VALUES (7,?,?,?,?,?)",
                source,source,from==null?null:OffsetDateTime.parse(from),to==null?null:OffsetDateTime.parse(to),state);
    }
    private static KeyPair keyPair() {
        try { var g=KeyPairGenerator.getInstance("RSA"); g.initialize(2048); return g.generateKeyPair(); }
        catch(Exception e) { throw new IllegalStateException(e); }
    }
    private static String b64(byte[] v) { return Base64.getUrlEncoder().withoutPadding().encodeToString(v); }
    private static String unsigned(BigInteger v) {
        byte[] b=v.toByteArray(); return b64(b[0]==0?Arrays.copyOfRange(b,1,b.length):b);
    }
    private static String token(int department,int lifetime) throws Exception {
        long now=Clock.systemUTC().instant().getEpochSecond();
        String input=b64(JSON.writeValueAsBytes(Map.of("alg","RS256","kid","search-test")))+"."
                +b64(JSON.writeValueAsBytes(Map.of("sub","12","departmentId",department,"iat",now,"exp",now+lifetime)));
        Signature s=Signature.getInstance("SHA256withRSA"); s.initSign(KEY.getPrivate());
        s.update(input.getBytes(StandardCharsets.US_ASCII)); return input+"."+b64(s.sign());
    }
    private static HttpServer upstream() {
        try {
            HttpServer server=HttpServer.create(new InetSocketAddress("localhost",0),0);
            server.createContext("/",e->{
                String path=e.getRequestURI().getPath(), body; int code=200;
                if(path.equals("/jwks")) {
                    var k=(RSAPublicKey)KEY.getPublic();
                    body=JSON.writeValueAsString(Map.of("keys",List.of(Map.of("kty","RSA","kid","search-test",
                            "alg","RS256","use","sig","n",unsigned(k.getModulus()),"e",unsigned(k.getPublicExponent())))));
                } else {
                    CALLS.incrementAndGet(); code=upstreamStatus;
                    forwardedToken=e.getRequestHeaders().getFirst("Authorization");
                    forwardedCaller=e.getRequestHeaders().getFirst("X-Caller-Service");
                    forwardedTrace=e.getRequestHeaders().getFirst("X-Request-Id");
                    if(path.endsWith("/seats")) body="[{\"seatId\":104,\"roomId\":7,\"seatNo\":\"A04\",\"powerSocketType\":\"NONE\",\"active\":true},{\"seatId\":101,\"roomId\":7,\"seatNo\":\"A01\",\"powerSocketType\":\"FIXED\",\"active\":true},{\"seatId\":102,\"roomId\":7,\"seatNo\":\"A02\",\"powerSocketType\":\"RAIL\",\"active\":true},{\"seatId\":103,\"roomId\":7,\"seatNo\":\"A03\",\"powerSocketType\":\"FIXED\",\"active\":false}]";
                    else if(path.endsWith("/open-windows")) {
                        String date=e.getRequestURI().getQuery().replace("date=","");
                        body="{\"roomId\":7,\"date\":\""+date+"\",\"available\":"+!windows.equals("[]")+",\"windows\":"+windows+",\"exceptionReason\":null}";
                    } else body=JSON.writeValueAsString(room);
                }
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(code,bytes.length);
                try(var out=e.getResponseBody()) { out.write(bytes); }
            }); server.start(); return server;
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
}
