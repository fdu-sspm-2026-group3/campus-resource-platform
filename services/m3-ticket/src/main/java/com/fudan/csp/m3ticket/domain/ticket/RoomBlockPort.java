package com.fudan.csp.m3ticket.domain.ticket;

import java.util.List;

/**
 * 对 M1 座位阻断的写回端口（REQ-X-001 / REQ-X-002）。
 *
 * <p>定义在领域侧、实现在 {@code infrastructure.M1RoomBlockClient}：
 * 应用层只关心"下架这张单的教室 / 释放这张单的阻断"，
 * 不关心是 HTTP、重试还是服务身份怎么拿。</p>
 *
 * <p>两个方法都<b>必须</b>幂等：M1 按 {@code source + sourceRef} 定位阻断生命周期，
 * 重试时返回首次结果。本服务的 outbox 重试就依赖这一点，
 * 否则补偿会把同一个座位下架两次。</p>
 */
public interface RoomBlockPort {

    /**
     * 整室无限期下架。
     *
     * @param ticketId    工单 ID，作为 M1 的 {@code sourceRef}
     * @param roomId      教室 ID
     * @param reason      写入 M1 阻断原因（可读文本）
     * @param requestedBy 发起人，M1 用于审计
     * @throws DownstreamUnavailableException 调用失败
     */
    BlockResult block(long ticketId, long roomId, String reason, long requestedBy);

    /**
     * 只释放本工单来源的阻断。
     *
     * @throws DownstreamUnavailableException 调用失败
     */
    ReleaseResult release(long ticketId, String reason);

    /**
     * @param affectedSeatCount 本次下架影响的座位数
     * @param alreadyApplied    M1 侧是否已在更早的请求中应用（幂等重放）
     */
    record BlockResult(int affectedSeatCount, boolean alreadyApplied) {
    }

    /**
     * @param restoredSeatCount 恢复的座位数
     * @param stillBlockedSeats 仍被其他来源阻断的座位（不得强行恢复）
     * @param alreadyApplied    M1 侧是否已在更早的请求中应用
     */
    record ReleaseResult(int restoredSeatCount, List<Long> stillBlockedSeats, boolean alreadyApplied) {

        public ReleaseResult {
            stillBlockedSeats = stillBlockedSeats == null ? List.of() : List.copyOf(stillBlockedSeats);
        }
    }
}
