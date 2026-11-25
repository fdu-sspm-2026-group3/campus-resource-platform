package com.fudan.csp.m3ticket.domain.ticket;

/**
 * outbox 里可能出现的待外发动作（{@code m3_outbox.action}，见 {@code V6}）。
 *
 * <p>写回 M1 与通知 d-notify 共用同一条补偿通道：退避表、认领窗口、{@code DEAD}
 * 处理完全一样，分成两张表就要把同一套重试逻辑抄两遍，运维排查也要查两处。
 * 两类动作的区别只在"补偿时调谁"，由 {@link #isRoomAction()} 分流。</p>
 *
 * <p><b>幂等键是动作自己带的，不是调用方传的。</b>键必须是"同一业务事实的同一个值"：
 * 重试、重复点击、后台二次扫描都应该落回同一行 outbox、同一条 M1 阻断、同一条通知。
 * 单次写回/升级/评价保持工单与动作键；可重复通知附加持久流转 ID，
 * 不使用时间戳、随机数或重试次数作为业务事实键。</p>
 */
public enum OutboxAction {

    /** 开工 → 整室无限期下架（REQ-X-001），键与 M1 契约同值。 */
    BLOCK_ROOM(true, "M3_MAINTENANCE", "block"),

    /** 验收通过 / 取消 → 释放本工单来源的阻断（REQ-X-002）。 */
    RELEASE_ROOM(true, "M3_MAINTENANCE", "release"),

    /** 派单通知（REQ-M3-002 / REQ-X-010），发模板 {@code TICKET_DISPATCHED}。 */
    NOTIFY_DISPATCHED(false, "M3_NOTIFY", "dispatched"),

    /** 超时未接单升级（REQ-M3-004 ①），发模板 {@code TICKET_ESCALATED}。 */
    NOTIFY_DISPATCH_TIMEOUT(false, "M3_NOTIFY", "dispatch-timeout"),

    /** 超时未完工升级（REQ-M3-004 ②），发模板 {@code TICKET_ESCALATED}。 */
    NOTIFY_REPAIR_TIMEOUT(false, "M3_NOTIFY", "repair-timeout"),

    /** 评价完成通知（REQ-M3-006），发模板 {@code TICKET_ACCEPTED}（需要评分，故在评价时发）。 */
    NOTIFY_ACCEPTED(false, "M3_NOTIFY", "accepted"),

    NOTIFY_ASSIGNED(false, "M3_NOTIFY", "assigned"),
    NOTIFY_ACCEPTANCE_RESULT(false, "M3_NOTIFY", "acceptance-result");

    /** 升级时写进模板变量的级别：第一次升级是 1，维修阶段再升级是 2。 */
    public static final String LEVEL_FIRST = "1";

    public static final String LEVEL_SECOND = "2";

    private final boolean roomAction;
    private final String keyPrefix;
    private final String keySuffix;

    OutboxAction(boolean roomAction, String keyPrefix, String keySuffix) {
        this.roomAction = roomAction;
        this.keyPrefix = keyPrefix;
        this.keySuffix = keySuffix;
    }

    /** 是否写回 M1（否则是通知外发）。 */
    public boolean isRoomAction() {
        return roomAction;
    }

    /**
     * 幂等键：{@code M3_MAINTENANCE:{ticketId}:block|release} 与
     * {@code M3_NOTIFY:{ticketId}:{kind}}。
     *
     * <p>通知这条同时作为 d-notify 的 {@code bizKey}（契约要求请求头
     * {@code Idempotency-Key} 与 {@code bizKey} 相等），因此重试只发一条消息（REQ-D-012）。</p>
     */
    public String idempotencyKeyFor(long ticketId) {
        return keyPrefix + ":" + ticketId + ":" + keySuffix;
    }

    public String eventKey(long ticketId, long transitionId) {
        if (this != NOTIFY_ASSIGNED && this != NOTIFY_ACCEPTANCE_RESULT || transitionId < 1) {
            throw new IllegalArgumentException("Only committed event notifications have transition keys");
        }
        return idempotencyKeyFor(ticketId) + ":" + transitionId;
    }

    /**
     * 通知动作对应的模板码（{@code d-notify} 已登记的模板，见 docs/02 §5.3）。
     *
     * <p>两类升级共用 {@code TICKET_ESCALATED}：契约里没有为两个阶段各设模板码，
     * 阶段差异通过 {@code level} 与 {@code reason} 变量表达。</p>
     */
    public String templateCode() {
        return switch (this) {
            case NOTIFY_DISPATCHED -> "TICKET_DISPATCHED";
            case NOTIFY_DISPATCH_TIMEOUT, NOTIFY_REPAIR_TIMEOUT -> "TICKET_ESCALATED";
            case NOTIFY_ACCEPTED -> "TICKET_ACCEPTED";
            case NOTIFY_ASSIGNED -> "TICKET_ASSIGNED";
            case NOTIFY_ACCEPTANCE_RESULT -> "TICKET_ACCEPTANCE_RESULT";
            case BLOCK_ROOM, RELEASE_ROOM -> throw new IllegalStateException(
                    "写回动作没有模板：" + this);
        };
    }

    /** 对应的 M1 写回动作；通知动作没有。 */
    public DownstreamAction asDownstream() {
        return switch (this) {
            case BLOCK_ROOM -> DownstreamAction.BLOCK_ROOM;
            case RELEASE_ROOM -> DownstreamAction.RELEASE_ROOM;
            default -> throw new IllegalStateException("通知动作没有 M1 写回：" + this);
        };
    }
}
