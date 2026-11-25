package com.fudan.csp.m3ticket.domain.ticket;

/**
 * 一次状态迁移请求（开工 / 完工 / 验收 / 退回 / 取消通用）。
 *
 * <p>字段刻意只有五个：动作决定了目标状态，备注是唯一可选的业务内容。
 * 若让每个动作各带一个 Command 类型，五个类会各自演化出不同的校验位置，
 * 而它们的失败语义（409 表外流转、403 关系不符、幂等冲突）完全一致。</p>
 *
 * @param ticketId   工单 ID（路径参数）
 * @param operatorId 操作人，取自 JWT {@code sub}，不来自请求体
 * @param action     触发动作，目标状态由 {@link TicketAction#targetStatus()} 决定
 * @param note       备注：维修说明 / 退回原因 / 取消原因，按动作落不同列
 */
public record TransitionCommand(long ticketId, long operatorId, TicketAction action, String note) {
}
