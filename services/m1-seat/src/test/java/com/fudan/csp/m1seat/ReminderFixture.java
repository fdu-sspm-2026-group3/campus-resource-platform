package com.fudan.csp.m1seat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.test.context.DynamicPropertyRegistry;

/** HTTP-only D-notify simulator preserving idempotent bodies, scheduled state and lost acknowledgements. */
class ReminderFixture extends RoomBlockFixture {
    final Map<String,JsonNode> bodies=new ConcurrentHashMap<>();
    final Map<String,String> states=new ConcurrentHashMap<>();
    final AtomicInteger posts=new AtomicInteger(),deletes=new AtomicInteger();
    volatile int notifyStatus=202,configStatus=200,before=15,grace=10,window=15;
    volatile int violationLimit=3,banDays=7;
    volatile boolean loseAck=false,failDelete=false;
    volatile String notifyBearer,notifyCaller;
    ReminderFixture() {
        server.createContext("/api/d/identity/v1/configs/",e->{
            String key=e.getRequestURI().getPath().replace("/api/d/identity/v1/configs/","");
            int value=switch(key) {case "m1.booking.max-hours"->4; case "m1.remind.before-minutes"->before;
                case "m1.remind.grace-minutes"->grace; case "m1.violation.limit"->violationLimit;
                case "m1.violation.ban-days"->banDays; default->window;};
            byte[] bytes=JSON.writeValueAsBytes(Map.of("key",key,"value",value,"version",1));
            e.getResponseHeaders().set("Content-Type","application/json"); e.sendResponseHeaders(configStatus,bytes.length);
            try(var out=e.getResponseBody()) {out.write(bytes);}
        });
        server.createContext("/api/d/notify/v1/messages",e->{
            int status=200; Object body=Map.of(); String path=e.getRequestURI().getPath();
            notifyBearer=e.getRequestHeaders().getFirst("Authorization"); notifyCaller=e.getRequestHeaders().getFirst("X-Caller-Service");
            if(e.getRequestMethod().equals("POST")) {
                posts.incrementAndGet(); JsonNode request=JSON.readTree(e.getRequestBody()); String key=request.path("bizKey").asText();
                if(!key.equals(e.getRequestHeaders().getFirst("Idempotency-Key"))) status=400;
                else if(notifyStatus!=202) status=notifyStatus;
                else {
                    JsonNode existing=bodies.putIfAbsent(key,request);
                    status=existing==null?202:existing.equals(request)?200:409;
                    states.putIfAbsent(key,"SCHEDULED"); body=response(key);
                    if(loseAck) status=503;
                }
            } else if(e.getRequestMethod().equals("DELETE")) {
                deletes.incrementAndGet(); String key=path.substring(path.lastIndexOf('/')+1);
                if(failDelete) status=503;
                else if("SCHEDULED".equals(states.get(key))) {states.put(key,"CANCELLED"); body=response(key);}
                else {status=states.containsKey(key)?409:404; body=Map.of("code","CONFLICT");}
            } else if(path.endsWith("/messages")) {
                String query=e.getRequestURI().getQuery();
                String key=java.net.URLDecoder.decode(query.split("&")[0].substring("bizKey=".length()),java.nio.charset.StandardCharsets.UTF_8);
                body=Map.of("items",bodies.containsKey(key)?List.of(response(key)):List.of(),"total",bodies.containsKey(key)?1:0,"page",0,"size",20);
            } else {
                String key=path.substring(path.lastIndexOf('/')+1); if(bodies.containsKey(key)) body=response(key); else status=404;
            }
            byte[] bytes=JSON.writeValueAsBytes(body); e.getResponseHeaders().set("Content-Type","application/json");
            e.sendResponseHeaders(status,bytes.length); try(var out=e.getResponseBody()) {out.write(bytes);}
        });
    }
    Map<String,Object> response(String key) {return Map.of("messageId",key,"bizKey",key,"status",states.get(key));}
    @Override void properties(DynamicPropertyRegistry p) {
        super.properties(p); String base="http://localhost:"+server.getAddress().getPort();
        p.add("m1.d-notify.base-url",()->base+"/api/d/notify/v1");
        p.add("m1.checkin.notify-token",()->"fixture-notify-token");
        p.add("m1.checkin.config-token",()->"fixture-config-token");
        p.add("m1.checkin.scheduling-enabled",()->"false"); p.add("m1.reminder.scheduling-enabled",()->"false");
    }
    void resetReminder() {reset(); bodies.clear(); states.clear(); posts.set(0); deletes.set(0);
        notifyStatus=202; configStatus=200; before=15; grace=10; window=15; violationLimit=3; banDays=7;
        loseAck=false; failDelete=false;}
}
