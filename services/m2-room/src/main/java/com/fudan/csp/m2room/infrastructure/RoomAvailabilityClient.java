package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.SubmissionReadException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

/** REQ-M2-006：M1 是可预约性的唯一判定方，此客户端只校验协议并消费判定结果。 */
@Component
public final class RoomAvailabilityClient {
    private static final Set<String> TYPES = Set.of("SEAT_RESERVATION", "ROOM_BLOCK", "UNAVAILABLE_MASTER", "OUT_OF_OPEN_WINDOW");
    private final String base;
    private final String serviceToken;
    private final RestTemplate rest;

    public RoomAvailabilityClient(@Value("${csp.seat.base-url}") String base,
            @Value("${csp.seat.service-token}") String serviceToken,
            @Value("${csp.seat.connect-timeout-ms}") int connectTimeout,
            @Value("${csp.seat.read-timeout-ms}") int readTimeout) {
        this.base = base.strip().replaceAll("/+$", "");
        this.serviceToken = serviceToken;
        if (connectTimeout <= 0 || readTimeout <= 0) throw new IllegalArgumentException("Timeouts must be positive");
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeout)).build());
        factory.setReadTimeout(readTimeout);
        rest = new RestTemplate(factory);
    }

    public void requireBookable(long roomId, OffsetDateTime from, OffsetDateTime to, String traceId) {
        if (roomId <= 0 || from == null || to == null || !from.toInstant().isBefore(to.toInstant())) {
            throw new IllegalArgumentException("A positive roomId and ordered time range are required");
        }
        // 不接受申请人令牌参数，专用服务凭证缺失时也不降级为申请人身份。
        if (base.isBlank() || serviceToken.isBlank()) throw SubmissionReadException.unavailable();
        URI uri;
        try {
            uri = UriComponentsBuilder.fromUriString(base).path("/availability-check")
                    .queryParam("roomId", "{roomId}").queryParam("from", "{from}").queryParam("to", "{to}")
                    // 整点也保留秒，满足契约 date-time 及 M1 的 Instant 参数绑定。
                    .encode().buildAndExpand(Map.of("roomId", roomId,
                            "from", DateTimeFormatter.ISO_INSTANT.format(from),
                            "to", DateTimeFormatter.ISO_INSTANT.format(to))).toUri();
        } catch (IllegalArgumentException failure) {
            throw SubmissionReadException.unavailable();
        }
        var headers = new HttpHeaders();
        headers.setBearerAuth(serviceToken);
        headers.set("X-Caller-Service", "m2-room");
        headers.set("X-Request-Id", traceId);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var response = rest.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
                JsonNode body = response.getBody();
                if (response.getStatusCode() != HttpStatus.OK || !validResponse(body, roomId)) {
                    throw SubmissionReadException.unavailable();
                }
                // 不从座位计数或冲突类型重算结论；预检查成功也不是锁定资源。
                if (!body.path("bookable").booleanValue()) throw SubmissionReadException.roomConflict();
                return;
            } catch (RestClientResponseException failure) {
                // M1 的 401/403 是服务调用失败，不能伪装成申请人没有提交权限。
                if (!failure.getStatusCode().is5xxServerError()) throw SubmissionReadException.unavailable();
            } catch (ResourceAccessException failure) {
                // GET 可安全重试；不传播可能包含凭证或上游诊断的异常文本。
            } catch (RestClientException | IllegalArgumentException failure) {
                throw SubmissionReadException.unavailable();
            }
        }
        throw SubmissionReadException.unavailable();
    }

    private static boolean validResponse(JsonNode body, long roomId) {
        if (body == null || !body.isObject() || !body.path("roomId").isIntegralNumber()
                || !body.path("roomId").canConvertToLong() || body.path("roomId").longValue() != roomId
                || !body.path("bookable").isBoolean() || !body.path("conflicts").isArray()
                || !nonnegativeInteger(body.path("totalSeats")) || !nonnegativeInteger(body.path("occupiedSeats"))) return false;
        for (JsonNode conflict : body.path("conflicts")) {
            if (!conflict.isObject() || !conflict.path("type").isTextual()
                    || !TYPES.contains(conflict.path("type").textValue())) return false;
            String type = conflict.path("type").textValue();
            if (type.equals("ROOM_BLOCK") && (!conflict.path("source").isTextual()
                    || !Set.of("M2_APPROVAL", "M3_MAINTENANCE").contains(conflict.path("source").textValue())
                    || !conflict.path("sourceRef").isTextual() || conflict.path("sourceRef").textValue().isEmpty()
                    || conflict.path("sourceRef").textValue().length() > 64)) return false;
            if (type.equals("SEAT_RESERVATION")) {
                if (!nonnegativeInteger(conflict.path("count")) || !conflict.path("sampleSeatNos").isArray()) return false;
                for (JsonNode seatNo : conflict.path("sampleSeatNos")) if (!seatNo.isTextual()) return false;
            }
        }
        return true;
    }

    private static boolean nonnegativeInteger(JsonNode value) {
        // 契约没有 occupiedSeats <= totalSeats 的约束，不能据此拒绝有效结果。
        return value.isIntegralNumber() && value.bigIntegerValue().signum() >= 0;
    }
}
