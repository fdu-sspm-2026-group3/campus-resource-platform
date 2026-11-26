package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;
import java.net.http.HttpClient;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.*;

@Service
public class WorkflowEventDispatcher {
    record Event(long id, long lease, int attempts, String channel, String key, JsonNode payload) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final RestTemplate rest;
    private final String identity, notify, token;
    private final boolean enabled;
    public WorkflowEventDispatcher(JdbcTemplate jdbc, ObjectMapper json, ObjectProvider<Clock> clocks,
            @Value("${csp.identity.base-url:}") String identity,
            @Value("${csp.room.notify-base-url:}") String notify,
            @Value("${csp.room.service-token:}") String token,
            @Value("${csp.room.outbox-scheduling-enabled:true}") boolean enabled,
            @Value("${csp.identity.connect-timeout-ms}") int connect,
            @Value("${csp.identity.read-timeout-ms}") int read) {
        this.jdbc = jdbc; this.json = json; this.clock = clocks.getIfAvailable(Clock::systemUTC);
        this.identity = identity.replaceAll("/+$", ""); this.notify = notify.replaceAll("/+$", "");
        this.token = token; this.enabled = enabled;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connect)).build());
        factory.setReadTimeout(read); this.rest = new RestTemplate(factory);
    }
    @Scheduled(fixedDelayString="${csp.room.outbox-poll-ms:30000}")
    public void tick() { if (enabled) dispatchDue(clock.instant()); }
    public int dispatchDue(Instant now) {
        var at = BookingSubmissionRepository.at(now);
        var rows = jdbc.query("UPDATE m2_event_outbox SET lease_version=lease_version+1,attempts=attempts+1,"
                + "next_retry_at=?,updated_at=? WHERE id IN (SELECT id FROM m2_event_outbox"
                + " WHERE status='PENDING' AND deleted_at IS NULL AND next_retry_at<=?"
                + " ORDER BY id LIMIT 50 FOR UPDATE SKIP LOCKED)"
                + " RETURNING id,lease_version,attempts,channel,event_key,payload::text", (rs, i) ->
                        new Event(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getString(4), rs.getString(5), parse(rs.getString(6))),
                BookingSubmissionRepository.at(now.plusSeconds(120)), at, at);
        int count = 0;
        for (var event : rows) {
            boolean delivered = send(event);
            long seconds = Math.min(14400, 5L << Math.min(event.attempts() - 1, 11));
            int updated = jdbc.update("UPDATE m2_event_outbox SET status=?,last_error=?,next_retry_at=?,"
                    + "sent_at=?,updated_at=? WHERE id=? AND status='PENDING' AND lease_version=?",
                    delivered ? "SENT" : event.attempts() >= 8 ? "DEAD" : "PENDING",
                    delivered ? null : "EVENT_DELIVERY_UNAVAILABLE", BookingSubmissionRepository.at(now.plusSeconds(seconds)),
                    delivered ? at : null, at, event.id(), event.lease());
            if (delivered && updated == 1) count++;
        }
        return count;
    }
    private boolean send(Event e) {
        String base = "AUDIT".equals(e.channel()) ? identity : notify;
        if (base.isBlank() || token.isBlank()) return false;
        var headers = new HttpHeaders(); headers.setBearerAuth(token); headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Caller-Service", "m2-room"); headers.set("Idempotency-Key", e.key());
        headers.set("X-Request-Id", UUID.randomUUID().toString());
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var response = rest.exchange(base + ("AUDIT".equals(e.channel()) ? "/audit-events" : "/messages"),
                        HttpMethod.POST, new HttpEntity<>(e.payload(), headers), JsonNode.class);
                return "AUDIT".equals(e.channel()) ? response.getStatusCode().value() == 202
                        : notifyAccepted(response, e.key());
            } catch (RestClientResponseException failure) {
                if (!failure.getStatusCode().is5xxServerError()) return false;
            } catch (RestClientException failure) {
                // Persist a bounded marker, never tokens, response bodies or contact data.
            }
        }
        return false;
    }
    private boolean notifyAccepted(ResponseEntity<JsonNode> response, String key) {
        int status = response.getStatusCode().value();
        JsonNode body = response.getBody();
        // FAILED and SCHEDULED are durable acceptance; channel retries belong to D-notify.
        return (status == 200 || status == 202) && body != null
                && body.path("messageId").isTextual() && !body.path("messageId").asText().isBlank()
                && body.path("bizKey").isTextual() && key.equals(body.path("bizKey").asText())
                && Set.of("SENT", "SCHEDULED", "FAILED").contains(body.path("status").asText());
    }
    private JsonNode parse(String s) {
        try { return json.readTree(s); } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid event payload"); }
    }
}
