package com.fudan.csp.m3ticket.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.infrastructure.TicketAuditRepository;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@Service
public class TicketAuditDispatcher {
    private final TicketAuditRepository repository;
    private final ObjectMapper json;
    private final Clock clock;
    private final RestTemplate http;
    private final String base;
    private final String token;
    public TicketAuditDispatcher(TicketAuditRepository repository, ObjectMapper json, Clock clock,
            @Value("${m3.identity.base-url:}") String base, @Value("${m3.identity.service-token:}") String token) {
        this.repository = repository; this.json = json; this.clock = clock;
        this.base = base.replaceAll("/+$", ""); this.token = token;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(3000); http = new RestTemplate(factory);
    }
    @Scheduled(fixedDelayString = "${m3.audit.poll-interval-ms:30000}", initialDelayString = "${m3.audit.initial-delay-ms:30000}")
    public void poll() { dispatchDue(clock.instant()); }
    public int dispatchDue(Instant now) {
        int sent = 0;
        for (var row : repository.claim(now)) {
            boolean accepted = submit(row);
            repository.finish(row, accepted, now);
            if (accepted) sent++;
        }
        return sent;
    }
    private boolean submit(TicketAuditRepository.Row row) {
        if (base.isBlank() || token.isBlank()) return false;
        JsonNode payload;
        try { payload = json.readTree(row.payload()); }
        catch (Exception invalid) { return false; }
        var headers = new HttpHeaders();
        headers.setBearerAuth(token); headers.set("X-Caller-Service", "m3-ticket");
        headers.set("Idempotency-Key", row.eventId()); headers.set("X-Request-Id", payload.path("requestId").asText());
        // Identity independently checks the registered service binding and current AUDIT_SUBMIT.
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return http.exchange(base + "/audit-events", HttpMethod.POST, new HttpEntity<>(payload, headers),
                        JsonNode.class).getStatusCode().value() == 202;
            } catch (RestClientResponseException rejected) {
                if (!rejected.getStatusCode().is5xxServerError()) return false;
            } catch (RestClientException unavailable) {
                // Credentials, snapshots and upstream response bodies never enter error logs.
            }
        }
        return false;
    }
}
