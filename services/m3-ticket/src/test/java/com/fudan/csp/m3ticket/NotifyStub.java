package com.fudan.csp.m3ticket;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamUnavailableException;
import com.fudan.csp.m3ticket.domain.ticket.NotifyPort;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * d-notify 通知外发的测试替身：可控成功 / 失败，并记录每次调用。
 *
 * <p>与 {@link RoomBlockStub} 同理：这里要验证的是<b>本服务</b>在"通知成功"与
 * "通知失败"两种结果下是否守住了契约（幂等键、模板码、变量、失败不丢），
 * 不是 d-notify 能否真的发信。真实 HTTP 链路由 {@code DnotifyClient} 承担。</p>
 */
public class NotifyStub implements NotifyPort {

    /** 置 true 后所有调用抛 {@link DownstreamUnavailableException}，模拟 d-notify 不可用。 */
    static volatile boolean failing;

    /** 按调用顺序记录 {@code templateCode|bizKey|userId|变量}。 */
    static final List<String> CALLS = new CopyOnWriteArrayList<>();

    static void reset() {
        failing = false;
        CALLS.clear();
    }

    @Override
    public void send(String bizKey, String templateCode, long recipientId,
            Map<String, String> variables) {
        CALLS.add(templateCode + "|" + bizKey + "|" + recipientId + "|" + variables);
        if (failing) {
            throw new DownstreamUnavailableException(
                    "d-notify 拒绝通知：401 Unauthorized（服务身份未配置）");
        }
    }

    static List<String> calls() {
        return Collections.unmodifiableList(CALLS);
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        NotifyPort stubNotifyPort() {
            return new NotifyStub();
        }
    }
}
