package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.BookingFailure;
import com.fudan.csp.m2room.application.BookingRequest;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

/** External reads only; M1 owns all availability rules. No stale configuration fallback. */
@Component
public class SubmissionChecksClient {
    public record DurationConfig(String key, long version, int minutes) {}
    private final RestTemplate rest;
    private final String identity;
    private final String space;
    private final String m1;
    private final String serviceToken;

    public SubmissionChecksClient(@Value("${csp.identity.base-url}") String identity,
            @Value("${csp.room.space-base-url:}") String space,
            @Value("${csp.room.m1-base-url:}") String m1,
            @Value("${csp.room.service-token:}") String serviceToken,
            @Value("${csp.identity.connect-timeout-ms}") int connectMs,
            @Value("${csp.identity.read-timeout-ms}") int readMs) {
        this.identity = trim(identity); this.space = trim(space); this.m1 = trim(m1);
        this.serviceToken = serviceToken;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectMs)).build());
        factory.setReadTimeout(readMs);
        rest = new RestTemplate(factory);
    }

    public JsonNode room(long roomId, String userToken, String trace) {
        JsonNode room = get(space, "/rooms/" + roomId, userToken, trace, true);
        if (!room.path("roomId").isIntegralNumber() || !room.path("roomId").canConvertToLong()
                || room.path("roomId").longValue() != roomId || !room.path("active").isBoolean()) {
            throw BookingFailure.upstream();
        }
        // Eligibility (including active=false) is decided by M1, not duplicated here.
        return room;
    }

    public DurationConfig duration(long roomId, String userToken, String trace) {
        String key = "m2.room." + roomId + ".max-booking-minutes";
        JsonNode config = get(identity, "/configs/" + key, userToken, trace, false);
        JsonNode value = config.path("value"), version = config.path("version");
        if (!key.equals(config.path("key").asText()) || !value.isIntegralNumber()
                || !value.canConvertToInt() || value.intValue() < 60 || !version.isIntegralNumber()
                || !version.canConvertToLong() || version.longValue() < 1) throw BookingFailure.upstream();
        return new DurationConfig(key, version.longValue(), value.intValue());
    }

    public void availability(BookingRequest request, String trace) {
        availability(request.roomId(), request.from(), request.to(), trace);
    }

    public void availability(long roomId, Instant from, Instant to, String trace) {
        if (serviceToken.isBlank()) throw BookingFailure.upstream();
        String path = UriComponentsBuilder.fromPath("/availability-check")
                .queryParam("roomId", roomId).queryParam("from", from)
                .queryParam("to", to).build().encode().toUriString();
        JsonNode result = get(m1, path, serviceToken, trace, false);
        if (!result.path("roomId").isIntegralNumber() || !result.path("roomId").canConvertToLong()
                || result.path("roomId").longValue() != roomId
                || !result.path("bookable").isBoolean() || !result.path("conflicts").isArray()
                || !nonnegativeInteger(result.path("totalSeats"))
                || !nonnegativeInteger(result.path("occupiedSeats"))) throw BookingFailure.upstream();
        if (!result.path("bookable").booleanValue()) {
            throw new BookingFailure(409, "ROOM_TIME_CONFLICT", "该教室在申请时段不可预约");
        }
    }

    private JsonNode get(String base, String path, String token, String trace, boolean roomLookup) {
        if (base.isBlank() || token.isBlank()) throw BookingFailure.upstream();
        var headers = new HttpHeaders();
        headers.setBearerAuth(token); headers.set("X-Caller-Service", "m2-room");
        headers.set("X-Request-Id", trace);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var response = rest.exchange(base + path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
                if (response.getStatusCode() != HttpStatus.OK || response.getBody() == null
                        || !response.getBody().isObject()) throw BookingFailure.upstream();
                return response.getBody();
            } catch (RestClientResponseException failure) {
                if (roomLookup && failure.getStatusCode().value() == 404) {
                    throw new BookingFailure(404, "RESOURCE_NOT_FOUND", "目标教室不存在");
                }
                if (!failure.getStatusCode().is5xxServerError() || attempt == 2) throw BookingFailure.upstream();
            } catch (RestClientException failure) {
                if (attempt == 2) throw BookingFailure.upstream();
            }
        }
        throw BookingFailure.upstream();
    }

    private static boolean nonnegativeInteger(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue() >= 0;
    }
    private static String trim(String value) { return value.replaceAll("/+$", ""); }
}
