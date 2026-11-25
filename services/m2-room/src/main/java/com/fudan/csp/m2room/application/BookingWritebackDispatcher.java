package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.infrastructure.BookingOutboxRepository;
import com.fudan.csp.m2room.infrastructure.BookingOutboxRepository.Row;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@Service
public class BookingWritebackDispatcher {
    private static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(5), Duration.ofSeconds(15),
            Duration.ofSeconds(45), Duration.ofMinutes(2), Duration.ofMinutes(5), Duration.ofMinutes(15),
            Duration.ofHours(1), Duration.ofHours(4));
    private final BookingOutboxRepository outbox;
    private final RestTemplate rest;
    private final Clock clock;
    private final String base, token;
    private final boolean scheduling;
    private final ClaimConfirmationWriter confirmation;

    public BookingWritebackDispatcher(BookingOutboxRepository outbox, ObjectProvider<Clock> clocks,
            @Value("${csp.room.m1-base-url:}") String base,
            @Value("${csp.room.service-token:}") String token,
            @Value("${csp.room.outbox-scheduling-enabled:true}") boolean scheduling,
            @Value("${csp.identity.connect-timeout-ms}") int connectMs,
            @Value("${csp.identity.read-timeout-ms}") int readMs, ClaimConfirmationWriter confirmation) {
        this.outbox = outbox; this.base = base.replaceAll("/+$", ""); this.token = token;
        this.scheduling = scheduling; this.clock = clocks.getIfAvailable(Clock::systemUTC);
        this.confirmation = confirmation;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectMs)).build());
        factory.setReadTimeout(readMs); rest = new RestTemplate(factory);
    }

    public boolean initial(long id) {
        Instant now = clock.instant();
        var rows = outbox.claim(now, id);
        return !rows.isEmpty() && dispatch(rows.get(0), now);
    }

    @Scheduled(fixedDelayString = "${csp.room.outbox-poll-ms:30000}")
    public void tick() { if (scheduling) dispatchDue(clock.instant()); }

    public int dispatchDue(Instant now) {
        int sent = 0;
        for (Row row : outbox.claim(now, null)) if (dispatch(row, now)) sent++;
        return sent;
    }

    private boolean dispatch(Row row, Instant now) {
        boolean delivered = false;
        boolean conflict = false;
        JsonNode result = null;
        if (!base.isBlank() && !token.isBlank()) {
            var headers = new HttpHeaders(); headers.setBearerAuth(token);
            headers.setContentType(MediaType.APPLICATION_JSON); headers.set("X-Caller-Service", "m2-room");
            headers.set("Idempotency-Key", row.key());
            // The business id identifies the original operation; request-id is a valid per-attempt UUID.
            headers.set("X-Request-Id", java.util.UUID.randomUUID().toString());
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    String endpoint = "CLAIM_ROOM".equals(row.action()) ? "/room-blocks:claim"
                            : "BLOCK_ROOM".equals(row.action()) ? "/room-blocks:block" : "/room-blocks:release";
                    var response = rest.exchange(base + endpoint,
                            HttpMethod.POST, new HttpEntity<>(row.payload(), headers), JsonNode.class);
                    var body = response.getBody();
                    String count = "RELEASE_ROOM".equals(row.action()) ? "restoredSeatCount" : "affectedSeatCount";
                    delivered = response.getStatusCode().is2xxSuccessful() && body != null
                            && body.path(count).isIntegralNumber() && body.path(count).canConvertToInt()
                            && body.path(count).intValue() >= 0 && body.path("alreadyApplied").isBoolean();
                    if ("CLAIM_ROOM".equals(row.action())) delivered = delivered
                            && body.path("roomId").isIntegralNumber() && body.path("roomId").asLong() == row.payload().path("roomId").asLong()
                            && "M2_APPROVAL".equals(body.path("source").asText())
                            && row.payload().path("sourceRef").asText().equals(body.path("sourceRef").asText())
                            && "ACTIVE".equals(body.path("status").asText());
                    result = body;
                    break;
                } catch (RestClientResponseException failure) {
                    if ("CLAIM_ROOM".equals(row.action()) && failure.getStatusCode().value() == 409) {
                        try {
                            result = new com.fasterxml.jackson.databind.ObjectMapper().readTree(failure.getResponseBodyAsString());
                            conflict = "ROOM_TIME_CONFLICT".equals(result.path("code").asText())
                                    && result.path("traceId").isTextual() && result.path("message").isTextual()
                                    && result.path("details").isObject();
                            delivered = conflict;
                        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { }
                    }
                    if (!failure.getStatusCode().is5xxServerError()) break;
                } catch (RestClientException failure) {
                    // Leave a bounded, non-sensitive error marker; do not copy tokens or response bodies.
                }
            }
        }
        if (delivered) {
            try { return confirmation.complete(row, conflict, result, now); }
            catch (org.springframework.dao.DataAccessException failure) { return false; }
        }
        boolean dead = row.attempts() >= BACKOFF.size();
        Duration delay = row.attempts() == 0 ? Duration.ZERO
                : BACKOFF.get(Math.min(row.attempts() - 1, BACKOFF.size() - 1));
        outbox.failed(row, delay, dead, now);
        return false;
    }
}
