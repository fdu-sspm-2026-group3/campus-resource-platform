package com.fudan.csp.m3ticket.infrastructure;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamUnavailableException;
import com.fudan.csp.m3ticket.domain.ticket.NotifyPort;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * d-notify 通知外发的 HTTP 实现（契约 {@code d-notify.v1.yaml} 的 {@code POST /messages}）。
 *
 * <p>三条来自通知契约的硬约束：</p>
 * <ul>
 *   <li>请求头 {@code Idempotency-Key} 必须等于请求体的 {@code bizKey}，否则 400 不受理</li>
 *   <li>模板变量必须覆盖模板声明的全部变量，否则拒绝发送（REQ-D-014）</li>
 *   <li>渠道用 {@code AUTO}：按用户偏好与实际可用渠道路由，M3 不替用户决定走站内还是邮件</li>
 * </ul>
 *
 * <p><b>服务身份未配置时直接判失败，不发必然 401 的请求</b>（与 {@link M1RoomBlockClient} 同一处理）：
 * 让通知落到 outbox 并留在"待补偿"里，而不是把"没配身份"伪装成"d-notify 故障"。</p>
 *
 * <p>重试只对网络异常与 5xx 做（最多 2 次，R-14）：通知的幂等键是 bizKey，
 * 重复提交只会命中首次结果；4xx 是请求本身不合契约，重发不会变好。</p>
 */
@Component
public class DnotifyClient implements NotifyPort {

    private static final Logger log = LoggerFactory.getLogger(DnotifyClient.class);

    private static final String CALLER_SERVICE = "m3-ticket";
    private static final String CHANNEL_AUTO = "AUTO";
    private static final int MAX_RETRIES = 2;

    private final RestClient client;
    private final String serviceToken;

    public DnotifyClient(
            @Value("${m3.downstream.dnotify.base-url}") String baseUrl,
            @Value("${m3.downstream.dnotify.service-token:}") String serviceToken,
            @Value("${m3.downstream.dnotify.connect-timeout:1s}") Duration connectTimeout,
            @Value("${m3.downstream.dnotify.read-timeout:3s}") Duration readTimeout) {
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) connectTimeout.toMillis());
        factory.setReadTimeout((int) readTimeout.toMillis());
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.serviceToken = serviceToken;
    }

    @Override
    public void send(String bizKey, String templateCode, long recipientId,
            Map<String, String> variables) {
        if (recipientId <= 0) {
            // 收件人算不出来（例如升级没有可用的上级账号）：这是配置/数据问题，重试不会变好，
            // 但也不能悄悄跳过 —— 抛出去让 outbox 记下原因，最终以 DEAD 摆在待补偿列表里
            throw new DownstreamUnavailableException("通知收件人为空：" + templateCode + " " + bizKey);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bizKey", bizKey);
        body.put("templateCode", templateCode);
        body.put("channel", CHANNEL_AUTO);
        body.put("recipients", List.of(Map.of("userId", recipientId)));
        body.put("variables", variables);

        post(bizKey, body);
    }

    private void post(String bizKey, Map<String, Object> body) {
        if (serviceToken == null || serviceToken.isBlank()) {
            throw new DownstreamUnavailableException(
                    "M3 通知服务身份未配置（D_NOTIFY_M3_TOKEN 为空，GAP-052）");
        }
        RuntimeException last = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                client.post()
                        .uri("/messages")
                        .header("Authorization", "Bearer " + serviceToken)
                        .header("X-Caller-Service", CALLER_SERVICE)
                        .header("Idempotency-Key", bizKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .toBodilessEntity();
                return;
            } catch (RestClientResponseException e) {
                last = e;
                if (e.getStatusCode().is4xxClientError()) {
                    throw new DownstreamUnavailableException(
                            "d-notify 拒绝通知：" + e.getStatusCode() + " " + e.getResponseBodyAsString(), e);
                }
            } catch (ResourceAccessException e) {
                last = e;
            }
            log.warn("d-notify 通知失败，第 {} 次重试（{}）", attempt + 1, bizKey);
        }
        throw new DownstreamUnavailableException("d-notify 通知失败：" + bizKey, last);
    }
}
