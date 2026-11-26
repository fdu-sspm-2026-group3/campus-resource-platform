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
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Actual HTTP/JWKS fixture shared by the two independent red/green blocks. */
class RoomBlockFixture implements AutoCloseable {
    static final ObjectMapper JSON=new ObjectMapper();
    static final Instant NOW=Instant.parse("2026-10-23T07:00:00Z");
    static final String FROM="2026-10-23T14:00:00+08:00",TO="2026-10-23T16:00:00+08:00";
    final KeyPair key;
    final HttpServer server;
    volatile int roomStatus=200,seatsStatus=200,auditStatus=202;
    volatile int authorizationStatus = 200;
    volatile boolean serviceAllowed = true;
    volatile List<Map<String,Object>> seats;
    volatile Map<String,Object> lastAudit;
    volatile String auditKey,auditBearer;
    final AtomicInteger calls=new AtomicInteger(),auditCalls=new AtomicInteger();
    final Set<String> acceptedEvents=java.util.concurrent.ConcurrentHashMap.newKeySet();
    volatile java.util.concurrent.CountDownLatch auditSignal=new java.util.concurrent.CountDownLatch(1);
    RoomBlockFixture() {
        try {
            var generator=KeyPairGenerator.getInstance("RSA"); generator.initialize(2048); key=generator.generateKeyPair();
            server=HttpServer.create(new InetSocketAddress("localhost",0),0);
            server.createContext("/",e->{
                String path=e.getRequestURI().getPath(),body; int code=200;
                if(path.equals("/jwks")) {
                    var k=(RSAPublicKey)key.getPublic();
                    body=JSON.writeValueAsString(Map.of("keys",List.of(Map.of("kty","RSA","kid","block-test",
                            "alg","RS256","use","sig","n",unsigned(k.getModulus()),"e",unsigned(k.getPublicExponent())))));
                } else if(path.endsWith("/authorize")) {
                    code = authorizationStatus;
                    body = JSON.writeValueAsString(Map.of("allowed", serviceAllowed, "reason", "CURRENT",
                            "matchedRoles", List.of()));
                } else if(path.endsWith("/audit-events")) {
                    auditCalls.incrementAndGet(); code=auditStatus;
                    lastAudit=JSON.readValue(e.getRequestBody(),Map.class);
                    auditKey=e.getRequestHeaders().getFirst("Idempotency-Key");
                    auditBearer=e.getRequestHeaders().getFirst("Authorization");
                    if(code==202) acceptedEvents.add(String.valueOf(lastAudit.get("eventId")));
                    auditSignal.countDown();
                    body="{}";
                } else {
                    calls.incrementAndGet();
                    if(path.endsWith("/seats")) { code=seatsStatus; body=JSON.writeValueAsString(seats); }
                    else if(path.contains("/seats/")) body=JSON.writeValueAsString(seats.get(0));
                    else if(path.endsWith("/open-windows")) body="{\"roomId\":7,\"date\":\"2026-10-23\",\"available\":true,\"windows\":[{\"from\":\"00:00\",\"to\":\"24:00\"}]}";
                    else if(path.contains("/configs/")) {
                        String config=path.substring(path.lastIndexOf('/')+1);
                        body=JSON.writeValueAsString(Map.of("key",config,"value",config.endsWith("max-hours")?4:15,"version",1));
                    } else { code=roomStatus; body=JSON.writeValueAsString(Map.of("roomId",7,"name","自习室",
                            "departmentId",12,"visibility","DEPARTMENT","active",true,"floor",2,"capacity",60)); }
                }
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(code,bytes.length);
                try(var out=e.getResponseBody()) { out.write(bytes); }
            }); server.start(); reset();
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    void properties(DynamicPropertyRegistry p) {
        String base="http://localhost:"+server.getAddress().getPort();
        p.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",()->base+"/jwks");
        p.add("m1.d-space.base-url",()->base+"/api/d/space/v1");
        p.add("m1.d-identity.base-url",()->base+"/api/d/identity/v1");
        p.add("m1.room-blocks.m2-subject",()->"200"); p.add("m1.room-blocks.m3-subject",()->"300");
        p.add("m1.audit.token",()->"fixture-audit-token");
        p.add("m1.audit.scheduling-enabled",()->"false");
    }
    void reset() {
        roomStatus=200; seatsStatus=200; auditStatus=202; authorizationStatus=200; serviceAllowed=true;
        calls.set(0); auditCalls.set(0); acceptedEvents.clear();
        seats=List.of(seat(101,true),seat(102,true),seat(103,false)); lastAudit=null;
        auditSignal=new java.util.concurrent.CountDownLatch(1);
    }
    static Map<String,Object> seat(long id,boolean active) {
        return Map.of("seatId",id,"roomId",7,"seatNo","A"+id,"powerSocketType","FIXED","active",active);
    }
    static void clear(JdbcTemplate jdbc) {
        for(String table:List.of("room_claim_conflict_receipt","reservation_cancel_receipt","seat_reminder","seat_violation_outbox","seat_violation","seat_checkin_receipt","room_checkin_code","room_block_operation","room_block_audit_outbox","reservation_creation",
                "seat_state_change_log","seat_reservation","room_block")) {
            if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL",Boolean.class,table)))
                jdbc.update("DELETE FROM "+table);
        }
    }
    static String block(String source,String ref,String from,String to) throws Exception {
        var body=new LinkedHashMap<String,Object>(); body.put("roomId",7); body.put("scope","WHOLE_ROOM");
        body.put("source",source); body.put("sourceRef",ref); body.put("timeFrom",from); body.put("timeTo",to);
        body.put("reason","业务状态变化"); body.put("requestedBy",2048); return JSON.writeValueAsString(body);
    }
    String token(String subject,int lifetime) throws Exception {
        return token(subject,lifetime,List.of("SEAT_BOOK"));
    }
    String token(String subject,int lifetime,List<String> permissions) throws Exception {
        long now=NOW.getEpochSecond();
        String input=b64(JSON.writeValueAsBytes(Map.of("alg","RS256","kid","block-test")))+"."
                +b64(JSON.writeValueAsBytes(Map.of("sub",subject,"departmentId",12,"permissions",permissions,
                        "iat",now-1,"exp",now+lifetime)));
        Signature s=Signature.getInstance("SHA256withRSA"); s.initSign(key.getPrivate());
        s.update(input.getBytes(StandardCharsets.US_ASCII)); return input+"."+b64(s.sign());
    }
    private static String b64(byte[] v) { return Base64.getUrlEncoder().withoutPadding().encodeToString(v); }
    private static String unsigned(BigInteger v) { byte[] b=v.toByteArray(); return b64(b[0]==0?Arrays.copyOfRange(b,1,b.length):b); }
    @Override public void close() { server.stop(0); }
    @TestConfiguration static class FixedTime {
        @Bean @Primary Clock roomBlockClock() { return Clock.fixed(NOW,ZoneOffset.UTC); }
    }
}
