package com.fudan.csp.m3ticket.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import com.fudan.csp.m3ticket.domain.ticket.DownstreamUnavailableException;
import com.fudan.csp.m3ticket.domain.ticket.RoomBlockPort;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * M1 座位阻断写回的 HTTP 实现（契约 {@code m1-seat.v1.yaml} 的 {@code :block} / {@code :release}）。
 *
 * <p>三条来自 M1 契约的硬约束：</p>
 * <ul>
 *   <li>JWT 的 {@code sub} 必须是 M1 侧配置的 M3 服务账号，且
 *       {@code X-Caller-Service: m3-ticket} 与 {@code source} 一致 ——
 *       普通学生令牌与伪造标头都会被拒</li>
 *   <li>幂等键 {@code M3_MAINTENANCE:{ticketId}:block|release} 与本地 outbox 同一个值</li>
 *   <li>阻断为整室无限期：{@code timeFrom} / {@code timeTo} 同为 {@code null}</li>
 * </ul>
 *
 * <p>服务身份由 d-identity 受控发行并按环境注入。未配置 {@code service-token} 时
 * 本客户端不发请求，直接抛 {@link DownstreamUnavailableException}：让写回落到 outbox
 * 并返回 202，而不是拿一个必然 401 的请求去打 M1、把"没配身份"伪装成"M1 故障"。</p>
 *
 * <p>重试只对网络异常与 5xx 做（最多 2 次，R-14）：M1 的两个操作都是幂等的，
 * 4xx 是请求本身不对，重试只会放大错误。</p>
 *
 * <p>地址只来自 {@code m3.downstream.m1.base-url}（compose 里是 {@code m1-seat:8080}），
 * 构造器不再带宿主机端口的兜底默认值：跨服务调用必须走服务名，写了 {@code localhost:18xxx}
 * 的默认值就会在容器里指向自己，而 {@code check-cross-db.sh} 也会把它报成跨服务直连。</p>
 */
@Component
public class M1RoomBlockClient implements RoomBlockPort {
    public record MaintenanceImpact(long reservationCount, Instant checkedAt) {}

    private static final Logger log = LoggerFactory.getLogger(M1RoomBlockClient.class);

    private static final String SOURCE = "M3_MAINTENANCE";
    private static final String CALLER_SERVICE = "m3-ticket";
    private static final int MAX_RETRIES = 2;

    private final RestClient client;
    private final RestClient maintenanceClient;
    private final String serviceToken;

    public M1RoomBlockClient(
            @Value("${m3.downstream.m1.base-url}") String baseUrl,
            @Value("${m3.downstream.m1.service-token:}") String serviceToken,
            @Value("${m3.downstream.m1.connect-timeout:1s}") Duration connectTimeout,
            @Value("${m3.downstream.m1.read-timeout:3s}") Duration readTimeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) connectTimeout.toMillis());
        factory.setReadTimeout((int) readTimeout.toMillis());
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        // 云端地址以v1结尾；维修调用切换到v2，释放仍保留v1。
        String maintenanceUrl=baseUrl.replaceAll("/v1/?$", "/v2");
        this.maintenanceClient = RestClient.builder().baseUrl(maintenanceUrl).requestFactory(factory).build();
        this.serviceToken = serviceToken;
    }

    public Optional<MaintenanceImpact> impact(long roomId, String trace) {
        if (serviceToken == null || serviceToken.isBlank()) return Optional.empty();
        try {
            // 预估失败时直接降级，避免开工确认长时间等待。
            var request = maintenanceClient.get()
                    .uri(uri -> uri.path("/room-blocks/maintenance-impact").queryParam("roomId", roomId).build())
                    .headers(headers -> headers.setBearerAuth(serviceToken))
                    .header("X-Caller-Service", CALLER_SERVICE);
            if (trace != null) request.header("X-Request-Id", trace);
            var body = request.retrieve().body(JsonNode.class);
            if (body == null) return Optional.empty();
            var count = body.path("reservationCount");
            var room = body.path("roomId");
            if (!room.isIntegralNumber() || !room.canConvertToLong() || room.longValue() != roomId
                    || !count.isIntegralNumber() || !count.canConvertToLong() || count.longValue() < 0) {
                return Optional.empty();
            }
            return Optional.of(new MaintenanceImpact(count.longValue(), Instant.parse(body.path("checkedAt").asText())));
        } catch (RestClientException | DateTimeParseException failure) {
            return Optional.empty();
        }
    }

    @Override
    public BlockResult block(long ticketId, long roomId, String reason, long requestedBy) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("roomId", roomId);
        body.put("scope", "WHOLE_ROOM");
        body.put("timeFrom", null);
        body.put("timeTo", null);
        body.put("source", SOURCE);
        body.put("sourceRef", String.valueOf(ticketId));
        body.put("reason", reason);
        body.put("requestedBy", requestedBy);

        Map<String, Object> response = post("/room-blocks:block",
                DownstreamAction.BLOCK_ROOM.idempotencyKeyFor(ticketId), body);
        return new BlockResult(intOf(response.get("affectedSeatCount")),
                Boolean.TRUE.equals(response.get("alreadyApplied")));
    }

    @Override
    public ReleaseResult release(long ticketId, String reason) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("source", SOURCE);
        body.put("sourceRef", String.valueOf(ticketId));
        body.put("reason", reason);

        Map<String, Object> response = post("/room-blocks:release",
                DownstreamAction.RELEASE_ROOM.idempotencyKeyFor(ticketId), body);
        Object rawSeats = response.get("stillBlockedSeats");
        List<Long> stillBlocked = rawSeats instanceof List<?> list
                ? list.stream().map(item -> ((Number) item).longValue()).toList()
                : List.of();
        return new ReleaseResult(intOf(response.get("restoredSeatCount")), stillBlocked,
                Boolean.TRUE.equals(response.get("alreadyApplied")));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> post(String path, String idempotencyKey, Map<String, Object> body) {
        if (serviceToken == null || serviceToken.isBlank()) {
            throw new DownstreamUnavailableException("M3 服务身份未配置（M3_SERVICE_TOKEN 为空，GAP-036）");
        }
        RuntimeException last = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                return (path.equals("/room-blocks:block") ? maintenanceClient : client).post()
                        .uri(path)
                        .header("Authorization", "Bearer " + serviceToken)
                        .header("X-Caller-Service", CALLER_SERVICE)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .body(Map.class);
            } catch (RestClientResponseException e) {
                last = e;
                if (e.getStatusCode().is4xxClientError()) {
                    // 4xx 重试没有意义：身份不对或请求不合契约，重发只会重复失败
                    throw new DownstreamUnavailableException(
                            "M1 拒绝写回：" + e.getStatusCode() + " " + e.getResponseBodyAsString(), e);
                }
            } catch (RestClientException e) {
                last = e;
            }
            log.warn("M1 写回失败，第 {} 次重试（{} {}）", attempt + 1, path, idempotencyKey);
        }
        throw new DownstreamUnavailableException("M1 写回失败：" + path, last);
    }

    private static int intOf(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }
}
