package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.*;

/** A crash after HTTP acceptance safely replays the same eventId; credentials are never persisted. */
@Component
public class RoomBlockAuditDispatcher {
    private record Pending(String id,String payload) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final RestTemplate rest;
    private final String endpoint,token;
    private final long retrySeconds;
    private volatile boolean stopped;
    private final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(getClass());
    public RoomBlockAuditDispatcher(JdbcTemplate jdbc,ObjectMapper json,Clock clock,PlatformTransactionManager manager,
            @Value("${m1.d-identity.base-url}") String base,@Value("${m1.audit.token:}") String token,
            @Value("${m1.audit.retry-seconds:30}") long retrySeconds) {
        if(retrySeconds<1) throw new IllegalArgumentException("审计重试间隔必须为正");
        this.jdbc=jdbc; this.json=json; this.clock=clock; this.token=token; this.retrySeconds=retrySeconds;
        this.endpoint=base.replaceAll("/+$","")+"/audit-events";
        transactions=new TransactionTemplate(manager); transactions.setTimeout(20);
        var factory=new SimpleClientHttpRequestFactory(); factory.setConnectTimeout(1000); factory.setReadTimeout(3000);
        rest=new RestTemplate(factory);
    }
    @Scheduled(fixedDelayString="${m1.audit.poll-ms:30000}")
    public synchronized void dispatch() {
        if(stopped || token.isBlank()) return;
        try {
            // Each HTTP delivery owns only its queue row, never a business/source/room lock.
            for(int i=0;i<10 && !stopped;i++) if(!Boolean.TRUE.equals(transactions.execute(s->deliverNext()))) break;
        } catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException e) {
            log.warn("审计队列暂不可用 exception={}",e.getClass().getSimpleName());
        }
    }
    @jakarta.annotation.PreDestroy
    public void stop() {
        stopped=true;
        // Wait for any current delivery/queue transaction before the datasource or test container is closed.
        synchronized(this) { log.debug("审计后台投递已停止"); }
    }
    private boolean deliverNext() {
        var rows=jdbc.query("SELECT event_id,payload::text FROM room_block_audit_outbox WHERE status='PENDING' AND next_attempt_at<=? "
                +"ORDER BY created_at,event_id LIMIT 1 FOR UPDATE SKIP LOCKED",(r,n)->new Pending(r.getString(1),r.getString(2)),
                Timestamp.from(clock.instant()));
        if(rows.isEmpty()) return false;
        Pending row=rows.get(0);
        if(send(row)) jdbc.update("UPDATE room_block_audit_outbox SET status='SENT',sent_at=? WHERE event_id=?",
                Timestamp.from(clock.instant()),row.id());
        else jdbc.update("UPDATE room_block_audit_outbox SET attempts=attempts+1,next_attempt_at=? WHERE event_id=?",
                Timestamp.from(clock.instant().plusSeconds(retrySeconds)),row.id());
        return true;
    }
    private boolean send(Pending row) {
        var headers=new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON); headers.setBearerAuth(token);
        headers.set("X-Caller-Service","m1-seat"); headers.set("Idempotency-Key",row.id());
        try { headers.set("X-Request-Id",UUID.fromString(json.readTree(row.payload()).path("requestId").asText()).toString()); }
        catch(Exception e) { log.warn("审计事件格式错误 eventId={}",row.id()); return false; }
        for(int attempt=0;attempt<3;attempt++) {
            try {
                var result=rest.exchange(endpoint,HttpMethod.POST,new HttpEntity<>(row.payload(),headers),Void.class);
                if(result.getStatusCode().value()==202) return true;
                break;
            } catch(RestClientResponseException e) {
                if(!e.getStatusCode().is5xxServerError()) break;
            } catch(RestClientException e) { /* Same eventId can be retried safely after an uncertain HTTP outcome. */ }
        }
        log.warn("审计暂未投递，已保留待发 eventId={}",row.id());
        return false;
    }
}
