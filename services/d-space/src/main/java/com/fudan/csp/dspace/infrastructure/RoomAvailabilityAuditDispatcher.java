package com.fudan.csp.dspace.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@Component
public class RoomAvailabilityAuditDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(RoomAvailabilityAuditDispatcher.class);
    private record Pending(long id, UUID eventId, String payload) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final RestTemplate http;
    private final String endpoint;
    private final String token;
    private final long retrySeconds;
    private volatile boolean stopped;

    public RoomAvailabilityAuditDispatcher(JdbcTemplate jdbc, ObjectMapper json, Clock clock,
            PlatformTransactionManager manager, @Value("${dspace.d-identity.base-url}") String base,
            @Value("${dspace.audit.token:}") String token,
            @Value("${dspace.audit.retry-seconds:30}") long retrySeconds) {
        if (retrySeconds < 1) throw new IllegalArgumentException("Audit retry interval must be positive");
        this.jdbc = jdbc; this.json = json; this.clock = clock; this.token = token; this.retrySeconds = retrySeconds;
        this.endpoint = base.replaceAll("/+$", "") + "/audit-events";
        transactions = new TransactionTemplate(manager);
        transactions.setTimeout(20);
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(3000);
        http = new RestTemplate(factory);
        if (token.isBlank()) LOG.warn("审计凭据未配置，事件将保留待发 traceId=unavailable");
    }

    @Scheduled(fixedDelayString = "${dspace.audit.poll-ms:30000}")
    public synchronized void dispatch() {
        if (stopped || token.isBlank()) return;
        try {
            // Each transaction owns only an outbox row, never a room or receipt business lock.
            for (String table : new String[]{"room_availability_audit_outbox", "space_write_audit_outbox"}) {
                for (int count = 0; count < 10 && !stopped; count++) {
                    if (!Boolean.TRUE.equals(transactions.execute(s -> deliverNext(table)))) break;
                }
            }
        } catch (DataAccessException | TransactionException e) {
            LOG.warn("审计队列暂不可用 traceId=unavailable exception={}", e.getClass().getSimpleName());
        }
    }

    private boolean deliverNext(String table) {
        var rows = jdbc.query("SELECT id,event_id,payload::text FROM " + table + " "
                + "WHERE status='PENDING' AND deleted_at IS NULL AND next_attempt_at<=? "
                + "ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED",
                (r, n) -> new Pending(r.getLong(1), r.getObject(2, UUID.class), r.getString(3)),
                Timestamp.from(clock.instant()));
        if (rows.isEmpty()) return false;
        Pending row = rows.get(0);
        boolean accepted = send(row);
        var now = clock.instant();
        if (accepted) {
            jdbc.update("UPDATE " + table + " SET status='DELIVERED',delivered_at=?,"
                    + "updated_at=? WHERE id=?", Timestamp.from(now), Timestamp.from(now), row.id());
        } else {
            // Count failed delivery cycles, each containing at most two immediate retries.
            jdbc.update("UPDATE " + table + " SET attempts=attempts+1,next_attempt_at=?,"
                    + "updated_at=? WHERE id=?", Timestamp.from(now.plusSeconds(retrySeconds)),
                    Timestamp.from(now), row.id());
        }
        return true;
    }

    private boolean send(Pending row) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("X-Caller-Service", "d-space");
        headers.set("Idempotency-Key", row.eventId().toString());
        String traceId;
        try {
            traceId = UUID.fromString(json.readTree(row.payload()).path("requestId").asText()).toString();
        } catch (JsonProcessingException | IllegalArgumentException e) {
            LOG.warn("审计事件格式错误，保留待发 traceId={} eventId={}", row.eventId(), row.eventId());
            return false;
        }
        headers.set("X-Request-Id", traceId);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var response = http.exchange(endpoint, HttpMethod.POST, new HttpEntity<>(row.payload(), headers), Void.class);
                if (response.getStatusCode().value() == 202) return true;
                break;
            } catch (RestClientResponseException e) {
                if (!e.getStatusCode().is5xxServerError()) break;
            } catch (RestClientException e) {
                // Acceptance may have happened before a lost response; stable identity makes replay safe.
            }
        }
        LOG.warn("审计暂未确认接收，保留待发 traceId={} eventId={}", traceId, row.eventId());
        return false;
    }

    @jakarta.annotation.PreDestroy
    public void stop() {
        stopped = true;
        // Finish the current bounded HTTP/queue transaction before destroying the datasource.
        synchronized (this) { LOG.debug("审计投递已停止 traceId=unavailable"); }
    }
}
