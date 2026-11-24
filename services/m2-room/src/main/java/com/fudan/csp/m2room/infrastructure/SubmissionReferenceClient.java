package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.SubmissionReadException;
import java.net.http.HttpClient;
import java.time.Duration;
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

/** REQ-M2-002：只读取申请需要的外部事实；审批、冲突及持久化由后续用例负责。 */
@Component
public final class SubmissionReferenceClient {
    private final ReadEndpoint space;
    private final ReadEndpoint identity;

    public SubmissionReferenceClient(@Value("${csp.space.base-url}") String spaceBase,
            @Value("${csp.space.connect-timeout-ms}") int spaceConnect,
            @Value("${csp.space.read-timeout-ms}") int spaceRead,
            @Value("${csp.identity.base-url}") String identityBase,
            @Value("${csp.identity.connect-timeout-ms}") int identityConnect,
            @Value("${csp.identity.read-timeout-ms}") int identityRead) {
        space = new ReadEndpoint(spaceBase, spaceConnect, spaceRead);
        identity = new ReadEndpoint(identityBase, identityConnect, identityRead);
    }

    public RoomInfo readRoom(long roomId, String applicantToken, String traceId) {
        requireRoomId(roomId);
        JsonNode body = space.get("/rooms/" + roomId, applicantToken, traceId, true);
        if (!positiveLong(body.path("roomId")) || body.path("roomId").longValue() != roomId
                || !body.path("name").isTextual() || !body.path("location").isTextual()
                || !body.path("departmentId").isIntegralNumber() || !body.path("departmentId").canConvertToLong()
                || !body.path("capacity").isIntegralNumber() || !body.path("capacity").canConvertToInt()
                || body.path("capacity").intValue() < 0 || !body.path("active").isBoolean()) {
            throw SubmissionReadException.unavailable();
        }
        // 停用及开放窗口等可预约性仍由 M1 判定，不在这里重算。
        return new RoomInfo(roomId, body.path("name").textValue(), body.path("location").textValue(),
                body.path("departmentId").longValue(), body.path("capacity").intValue(), body.path("active").booleanValue());
    }

    public DurationConfig readDuration(long roomId, String applicantToken, String traceId) {
        requireRoomId(roomId);
        String key = "m2.room." + roomId + ".max-booking-minutes";
        JsonNode body = identity.get("/configs/" + key, applicantToken, traceId, false);
        JsonNode value = body.path("value");
        if (!body.path("key").isTextual() || !key.equals(body.path("key").textValue())
                || !positiveLong(body.path("version")) || !value.isIntegralNumber()
                || !value.canConvertToInt() || value.intValue() < 60) {
            throw SubmissionReadException.unavailable();
        }
        // 每次新申请读取当前值；60 仅为合法下限，绝不作为缺失时的默认值。
        return new DurationConfig(key, body.path("version").longValue(), value.intValue());
    }

    private static boolean positiveLong(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0;
    }

    private static void requireRoomId(long roomId) {
        if (roomId <= 0) throw new IllegalArgumentException("roomId must be positive");
    }

    public record RoomInfo(long roomId, String name, String location, long departmentId, int capacity, boolean active) { }
    public record DurationConfig(String key, long version, int maxBookingMinutes) { }

    private static final class ReadEndpoint {
        private final String base;
        private final RestTemplate rest;

        private ReadEndpoint(String base, int connectTimeout, int readTimeout) {
            this.base = base.strip().replaceAll("/+$", "");
            if (connectTimeout <= 0 || readTimeout <= 0) throw new IllegalArgumentException("Timeouts must be positive");
            var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(connectTimeout)).build());
            factory.setReadTimeout(readTimeout);
            rest = new RestTemplate(factory);
        }

        private JsonNode get(String path, String token, String traceId, boolean roomLookup) {
            if (base.isBlank() || token == null || token.isBlank()) throw SubmissionReadException.unavailable();
            var headers = new HttpHeaders();
            headers.setBearerAuth(token);
            headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
            headers.set("X-Caller-Service", "m2-room");
            headers.set("X-Request-Id", traceId);
            // 仅对只读 GET 的连接/读取故障和 5xx 重试；4xx、重定向或无效响应立即失败。
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    var response = rest.exchange(base + path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
                    JsonNode body = response.getBody();
                    if (response.getStatusCode() != HttpStatus.OK || body == null || !body.isObject()) {
                        throw SubmissionReadException.unavailable();
                    }
                    return body;
                } catch (RestClientResponseException failure) {
                    if (roomLookup && failure.getStatusCode().value() == 404) throw SubmissionReadException.roomNotFound();
                    if (!failure.getStatusCode().is5xxServerError()) throw SubmissionReadException.unavailable();
                } catch (ResourceAccessException failure) {
                    // 不保留底层异常文本，避免上游诊断信息或凭证出现在 API 和日志中。
                } catch (RestClientException | IllegalArgumentException failure) {
                    throw SubmissionReadException.unavailable();
                }
            }
            throw SubmissionReadException.unavailable();
        }
    }
}
