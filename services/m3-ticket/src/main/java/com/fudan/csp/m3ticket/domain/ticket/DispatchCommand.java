package com.fudan.csp.m3ticket.domain.ticket;

/**
 * 派单 / 改派入参（契约 {@code DispatchRequest}）。
 *
 * <p>{@code operatorId} 来自令牌主体而不是请求体：派单是管理动作，
 * 但"谁派的单"必须由身份服务给出，否则审计日志可以随便伪造。</p>
 *
 * <p>{@code reassign} 决定这是"改变状态的派单"还是"只换人的改派"，
 * 两者的前置状态不同（REPORTED / DISPATCHED），由应用层分别校验。</p>
 *
 * @param ticketId   工单 ID（来自路径参数）
 * @param assigneeId 维修人员用户 ID
 * @param note       派单备注，可空，最长 500 字
 * @param reassign   是否为改派
 * @param operatorId 操作人（令牌 sub）
 */
public record DispatchCommand(
        long ticketId,
        long assigneeId,
        String note,
        boolean reassign,
        long operatorId) {
}
