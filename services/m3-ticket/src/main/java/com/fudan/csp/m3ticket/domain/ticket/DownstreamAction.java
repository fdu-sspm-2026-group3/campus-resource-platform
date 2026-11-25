package com.fudan.csp.m3ticket.domain.ticket;

/**
 * 状态迁移对 M1 的副作用动作（契约 {@code DownstreamEffect.action}）。
 *
 * <p>不是每一次迁移都有副作用：完工与退回不碰 M1（下架在开工发起、恢复在验收发起），
 * 取消则要看本地是否真的存在生效中的阻断 —— 所以这个枚举只在"确实要调用"时出现。</p>
 */
public enum DownstreamAction {

    /** 开工 → 整室无限期下架（REQ-X-001）。 */
    BLOCK_ROOM("block"),

    /** 验收通过 / 取消 → 只释放本工单来源的阻断（REQ-X-002）。 */
    RELEASE_ROOM("release");

    private final String keySuffix;

    DownstreamAction(String keySuffix) {
        this.keySuffix = keySuffix;
    }

    /**
     * M1 契约要求的幂等键：{@code M3_MAINTENANCE:{ticketId}:{block|release}}。
     *
     * <p>用同一个值作为本地 outbox 的幂等键：重试时 M1 直接回首次结果，
     * 不会重复写阻断或重复恢复座位。</p>
     */
    public String idempotencyKeyFor(long ticketId) {
        return "M3_MAINTENANCE:" + ticketId + ":" + keySuffix;
    }
}
