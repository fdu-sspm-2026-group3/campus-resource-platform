package com.fudan.csp.m3ticket.domain.ticket;

/**
 * 故障类别（契约 {@code components.schemas.FaultCategory}）。
 *
 * <p>三处必须逐值一致：本枚举、契约 {@code FaultCategory}、
 * {@code V1__ticket_core.sql} 的 {@code ck_tickets_category}。
 * 派单时按类别匹配维修人员（REQ-M3-002）。</p>
 */
public enum FaultCategory {

    AIR_CONDITIONER,
    LIGHTING,
    PROJECTOR,
    NETWORK,
    PLUMBING,
    FURNITURE,
    CLEANING,
    OTHER
}
