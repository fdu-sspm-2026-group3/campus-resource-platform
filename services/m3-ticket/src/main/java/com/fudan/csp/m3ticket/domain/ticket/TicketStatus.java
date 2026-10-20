package com.fudan.csp.m3ticket.domain.ticket;

/**
 * 工单状态（REQ-M3-008）。
 *
 * <p>取值在<b>三处必须逐值一致</b>：本枚举、
 * {@code contracts/m3-ticket.v1.yaml} 的 {@code components.schemas.TicketStatus}、
 * {@code V1__ticket_core.sql} 中 {@code tickets.status} 的 CHECK 约束。</p>
 */
public enum TicketStatus {

    /** 已上报，待派单。 */
    REPORTED,

    /** 已派单，待维修人员接单。 */
    DISPATCHED,

    /** 维修中（此时该房间已被 M1 无限期下架）。 */
    IN_REPAIR,

    /** 已完工，待上报人验收。 */
    COMPLETED,

    /** 已验收通过 —— 终态，仅可评价。 */
    ACCEPTED,

    /** 已取消 —— 终态。 */
    CANCELLED;

    /** 终态没有任何迁出动作：{@code ACCEPTED} 只能评价，{@code CANCELLED} 直接结束。 */
    public boolean isTerminal() {
        return this == ACCEPTED || this == CANCELLED;
    }
}
