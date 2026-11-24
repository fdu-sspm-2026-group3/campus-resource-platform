package com.fudan.csp.m3ticket;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamUnavailableException;
import com.fudan.csp.m3ticket.domain.ticket.RoomBlockPort;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * M1 写回的测试替身：可控成功 / 失败，并记录调用次数。
 *
 * <p>为什么可以替身：这里要验证的是<b>本服务</b>在"下架成功"与"下架失败"两种结果下
 * 是否给出了契约要求的状态码与 outbox 记录，而不是 M1 能否真的接收请求。
 * M1 的接收端已由 G1 的 {@code RoomBlockHttpTest} 覆盖；把两个服务的可用性绑在一起，
 * 只会让 m3 的测试在 M1 改动时无谓变红（也违反 R-18 之外的一条常识：
 * 集成测试连真实依赖，单元级用例控结论）。</p>
 *
 * <p>真实 HTTP 链路由 {@code M1RoomBlockClient} 承担，它的超时、重试、
 * 服务身份缺失分支由 {@code OutboxRetryTest} 与部署验收覆盖。</p>
 */
public class RoomBlockStub implements RoomBlockPort {

    /** 置 true 后所有调用抛 {@link DownstreamUnavailableException}，模拟 M1 不可用。 */
    static volatile boolean failing;

    /** 释放时可指定"仍被其他来源阻断"的座位。 */
    static volatile List<Long> stillBlockedSeats = List.of();

    /** 记录调用顺序，形如 {@code block:12} / {@code release:12}。 */
    static final List<String> CALLS = Collections.synchronizedList(new ArrayList<>());

    record Writeback(long ticketId, Long roomId, String reason, Long requestedBy) {}

    static final List<Writeback> REQUESTS = Collections.synchronizedList(new ArrayList<>());

    static void reset() {
        failing = false;
        stillBlockedSeats = List.of();
        CALLS.clear();
        REQUESTS.clear();
    }

    @Override
    public BlockResult block(long ticketId, long roomId, String reason, long requestedBy) {
        CALLS.add("block:" + ticketId);
        REQUESTS.add(new Writeback(ticketId, roomId, reason, requestedBy));
        if (failing) {
            throw new DownstreamUnavailableException("M1 拒绝写回：401 Unauthorized（服务身份未配置）");
        }
        return new BlockResult(48, false);
    }

    @Override
    public ReleaseResult release(long ticketId, String reason) {
        CALLS.add("release:" + ticketId);
        REQUESTS.add(new Writeback(ticketId, null, reason, null));
        if (failing) {
            throw new DownstreamUnavailableException("M1 拒绝写回：503 Service Unavailable");
        }
        return new ReleaseResult(48 - stillBlockedSeats.size(), stillBlockedSeats, false);
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        RoomBlockPort stubRoomBlockPort() {
            return new RoomBlockStub();
        }
    }
}
