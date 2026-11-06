package com.fudan.csp.m3ticket.domain.ticket;

import java.util.List;

/**
 * 上报故障的领域输入（契约 {@code ReportTicketRequest} 去掉幂等键与请求头后的部分）。
 *
 * <p>{@code reporterId} 来自已验签 JWT 的 {@code sub}，<b>永不</b>从请求体读取 ——
 * 否则客户端可以冒充他人上报（R-07 / 契约 §5 的权限约定）。</p>
 */
public record ReportTicketCommand(
        long reporterId,
        long roomId,
        Long seatId,
        FaultCategory category,
        String description,
        List<String> images,
        String contactPhone) {

    public ReportTicketCommand {
        images = images == null ? List.of() : List.copyOf(images);
    }
}
