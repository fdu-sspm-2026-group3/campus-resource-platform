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

    public BookingWritebackDispatcher(BookingOutboxRepository outbox, ObjectProvider<Clock> clocks,
            @Value("${csp.room.m1-base-url:}") String base,
            @Value("${csp.room.service-token:}") String token,
            @Value("${csp.room.outbox-scheduling-enabled:true}") boolean scheduling,
            @Value("${csp.identity.connect-timeout-ms}") int connectMs,
            @Value("${csp.identity.read-timeout-ms}") int readMs) {
        this.outbox = outbox; this.base = base.replaceAll("/+$", ""); this.token = token;
        this.scheduling = scheduling; this.clock = clocks.getIfAvailable(Clock::systemUTC);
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
        if (!base.isBlank() && !token.isBlank()) {
            var headers = new HttpHeaders(); headers.setBearerAuth(token);
            headers.setContentType(MediaType.APPLICATION_JSON); headers.set("X-Caller-Service", "m2-room");
            headers.set("Idempotency-Key", row.key());
            // The business id identifies the original operation; request-id is a valid per-attempt UUID.
            headers.set("X-Request-Id", java.util.UUID.randomUUID().toString());
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    var response = rest.exchange(base + ("BLOCK_ROOM".equals(row.action())
                                    ? "/room-blocks:block" : "/room-blocks:release"),
                            HttpMethod.POST, new HttpEntity<>(row.payload(), headers), JsonNode.class);
                    var body = response.getBody();
                    String count = "BLOCK_ROOM".equals(row.action()) ? "affectedSeatCount" : "restoredSeatCount";
                    delivered = response.getStatusCode().is2xxSuccessful() && body != null
                            && body.path(count).isIntegralNumber() && body.path(count).canConvertToInt()
                            && body.path(count).intValue() >= 0 && body.path("alreadyApplied").isBoolean();
                    break;
                } catch (RestClientResponseException failure) {
                    if (!failure.getStatusCode().is5xxServerError()) break;
                } catch (RestClientException failure) {
                    // Leave a bounded, non-sensitive error marker; do not copy tokens or response bodies.
                }
            }
        }
        if (delivered) {
            try { return outbox.sent(row, now); }
            catch (org.springframework.dao.DataAccessException failure) { return false; }
        }
        boolean dead = row.attempts() >= BACKOFF.size();
        Duration delay = row.attempts() == 0 ? Duration.ZERO
                : BACKOFF.get(Math.min(row.attempts() - 1, BACKOFF.size() - 1));
        outbox.failed(row, delay, dead, now);
        return false;
    }
}
