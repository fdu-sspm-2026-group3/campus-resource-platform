package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.*;

@Component
public class SeatViolationNotifier {
    private record Pending(long id,long reservation,long user,long room,long seat,Instant from,String payload) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final String endpoint,space,token,masterToken;
    private final RestTemplate rest;
    private final TransactionTemplate transactions;
    public SeatViolationNotifier(JdbcTemplate jdbc,ObjectMapper json,Clock clock,PlatformTransactionManager manager,
            @Value("${m1.d-notify.base-url:http://d-notify:8080/api/d/notify/v1}") String base,
            @Value("${m1.d-space.base-url}") String space,@Value("${m1.checkin.notify-token:}") String token,
            @Value("${m1.checkin.config-token:}") String masterToken) {
        this.jdbc=jdbc; this.json=json; this.clock=clock; this.token=token; this.masterToken=masterToken;
        endpoint=base.replaceAll("/+$","")+"/messages"; this.space=space.replaceAll("/+$","");
        transactions=new TransactionTemplate(manager); transactions.setTimeout(40);
        var factory=new SimpleClientHttpRequestFactory(); factory.setConnectTimeout(1000); factory.setReadTimeout(3000);
        rest=new RestTemplate(factory);
    }
    public void runOnce() {
        if(token.isBlank()) return;
        // Preparing payload commits before delivery: even a crash after acceptance cannot change replay body.
        for(int i=0;i<20 && !Thread.currentThread().isInterrupted();i++) if(!Boolean.TRUE.equals(transactions.execute(s->next()))) break;
    }
    private boolean next() {
        var rows=jdbc.query("SELECT * FROM seat_violation_outbox WHERE status='PENDING' AND next_attempt_at<=? "
                +"ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED",(r,n)->new Pending(r.getLong("id"),r.getLong("reservation_id"),
                r.getLong("user_id"),r.getLong("room_id"),r.getLong("seat_id"),r.getTimestamp("time_from").toInstant(),r.getString("payload")),
                Timestamp.from(clock.instant()));
        if(rows.isEmpty()) return false;
        var row=rows.get(0); String key="m1:reservation:"+row.reservation()+":violated";
        try {
            if(row.payload()==null) {
                String payload=payload(row,key);
                jdbc.update("UPDATE seat_violation_outbox SET payload=CAST(? AS jsonb) WHERE id=?",payload,row.id());
                return true;
            }
            var headers=headers(token); headers.set("Idempotency-Key",key);
            boolean sent=false;
            for(int attempt=0;attempt<3;attempt++) {
                try {
                    int responseStatus=rest.exchange(endpoint,HttpMethod.POST,
                            new HttpEntity<>(row.payload(),headers),Void.class).getStatusCode().value();
                    sent=responseStatus==202 || responseStatus==200;
                    break;
                } catch(RestClientResponseException e) {if(!e.getStatusCode().is5xxServerError()) break;}
                catch(RestClientException e) { /* Stable bizKey permits safe retry after uncertain delivery. */ }
            }
            if(sent) jdbc.update("UPDATE seat_violation_outbox SET status='SENT',sent_at=? WHERE id=?",Timestamp.from(clock.instant()),row.id());
            else retry(row.id());
        } catch(RestClientException|IllegalArgumentException|com.fasterxml.jackson.core.JsonProcessingException e) {retry(row.id());}
        return true;
    }
    private String payload(Pending row,String key) throws com.fasterxml.jackson.core.JsonProcessingException {
        var stored=jdbc.query("SELECT response::text FROM reservation_creation WHERE response->>'reservationId'=? ORDER BY created_at,user_id,idempotency_key LIMIT 1",
                (r,n)->r.getString(1),""+row.reservation());
        String roomName=null,seatNo=null;
        if(!stored.isEmpty()) {
            JsonNode booking=json.readTree(stored.get(0)); roomName=booking.path("roomName").asText(null); seatNo=booking.path("seatNo").asText(null);
        }
        if(roomName==null || seatNo==null) {
            if(masterToken.isBlank()) throw new IllegalArgumentException();
            JsonNode room=master("/rooms/"+row.room()),seat=master("/seats/"+row.seat());
            if(room.path("roomId").asLong()!=row.room() || seat.path("seatId").asLong()!=row.seat()
                    || seat.path("roomId").asLong()!=row.room()) throw new IllegalArgumentException();
            roomName=room.path("name").asText(null); seatNo=seat.path("seatNo").asText(null);
        }
        if(roomName==null || roomName.isBlank() || seatNo==null || seatNo.isBlank()) throw new IllegalArgumentException();
        return json.writeValueAsString(Map.of("bizKey",key,"templateCode","SEAT_VIOLATED","channel","AUTO",
                "recipients",List.of(Map.of("userId",row.user())),"variables",Map.of("roomName",roomName,"seatNo",seatNo,
                        "timeFrom",row.from().atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime().toString())));
    }
    private JsonNode master(String path) {
        for(int attempt=0;;attempt++) {
            try {
                JsonNode value=rest.exchange(space+path,HttpMethod.GET,new HttpEntity<>(headers(masterToken)),JsonNode.class).getBody();
                if(value==null) throw new IllegalArgumentException(); return value;
            } catch(RestClientResponseException e) {if(!e.getStatusCode().is5xxServerError() || attempt>=2) throw e;}
            catch(RestClientException e) {if(attempt>=2) throw e;}
        }
    }
    private static HttpHeaders headers(String token) {
        var headers=new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON); headers.setBearerAuth(token);
        headers.set("X-Caller-Service","m1-seat"); headers.set("X-Request-Id",UUID.randomUUID().toString()); return headers;
    }
    private void retry(long id) {
        jdbc.update("UPDATE seat_violation_outbox SET attempts=attempts+1,next_attempt_at=? WHERE id=?",Timestamp.from(clock.instant().plusSeconds(30)),id);
    }
}
