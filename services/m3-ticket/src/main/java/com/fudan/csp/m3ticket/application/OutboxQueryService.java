package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.InvalidArgumentException;
import com.fudan.csp.m3ticket.domain.ticket.TicketManageRequiredException;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository.PendingRow;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 待补偿列表（REQ-X-007 / docs/05 GAP-053）。
 *
 * <p>这是 {@code m3_outbox} 的<b>唯一只读出口</b>：没有"重试一次"、没有"删除"。
 * 人工介入前先要判断根因（服务身份没配 / 下游真的挂了 / 数据被改坏），
 * 一个按钮盖过去只会把 {@code DEAD} 变成"看起来处理过了"。</p>
 *
 * <p>权限是 {@code TICKET_MANAGE}，且<b>认码不认人</b>：该码未在 d-identity 登记前，
 * 没有请求能通过 —— fail-closed 是刻意选择，理由见
 * {@link TicketManageRequiredException}。</p>
 */
@Service
public class OutboxQueryService {

    /** 允许的筛选值；契约 {@code OutboxStatus} 只有这三个。 */
    private static final Set<String> ALLOWED_STATUSES = Set.of("PENDING", "SENT", "DEAD");

    private static final int MAX_LIMIT = 200;

    private final M3OutboxRepository repository;

    public OutboxQueryService(M3OutboxRepository repository) {
        this.repository = repository;
    }

    /**
     * @param statuses 省略表示 {@code PENDING} + {@code DEAD}
     * @param limit    页大小，夹到 1~200
     */
    public OutboxView list(boolean admin, List<String> statuses, int limit) {
        if (!admin) {
            throw new TicketManageRequiredException("listPendingOutbox");
        }
        List<String> normalized = normalize(statuses);
        int safeLimit = Math.min(Math.max(limit, 1), MAX_LIMIT);
        return new OutboxView(repository.listPending(normalized, safeLimit),
                repository.countPending(normalized));
    }

    /**
     * 校验筛选值。
     *
     * <p>非法值直接拒绝而不是"忽略掉"：{@code ?status=PENDNG} 静默返回全部
     * 会让人以为筛出了结果，运维据此判断"没有卡住的外发"——这与丢数据同样危险。</p>
     */
    private static List<String> normalize(List<String> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            return List.of();
        }
        for (String status : statuses) {
            if (status == null || !ALLOWED_STATUSES.contains(status)) {
                throw new InvalidArgumentException("status 只支持 PENDING / SENT / DEAD",
                        java.util.Map.of("status", String.valueOf(status)));
            }
        }
        return List.copyOf(statuses);
    }

    /** 待补偿列表的一页。 */
    public record OutboxView(List<PendingRow> items, long total) {
    }
}
