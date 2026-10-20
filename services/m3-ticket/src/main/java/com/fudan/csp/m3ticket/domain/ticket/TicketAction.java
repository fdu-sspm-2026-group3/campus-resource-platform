package com.fudan.csp.m3ticket.domain.ticket;

/**
 * 触发状态迁移的动作（对应契约 {@code info.description §1} 状态机表的"触发动作"列）。
 *
 * <p><b>改派不是动作。</b>契约规定改派"不改变状态，仅替换 {@code assigneeId} 并记一条流转日志"，
 * 因此它<b>不经过</b> {@link TicketStateMachine#transit}，由 G3-20 单独实现
 * （数据库侧对应 {@code ticket_transitions} 中唯一允许同状态的 {@code REASSIGN}）。</p>
 */
public enum TicketAction {

    DISPATCH(TicketStatus.DISPATCHED),
    CANCEL(TicketStatus.CANCELLED),
    START(TicketStatus.IN_REPAIR),
    COMPLETE(TicketStatus.COMPLETED),
    ACCEPT(TicketStatus.ACCEPTED),
    REJECT(TicketStatus.IN_REPAIR);

    private final TicketStatus targetStatus;

    TicketAction(TicketStatus targetStatus) {
        this.targetStatus = targetStatus;
    }

    /** 该动作成功执行后的目标状态（与起始状态无关，因此可作为枚举常量固化）。 */
    public TicketStatus targetStatus() {
        return targetStatus;
    }
}
