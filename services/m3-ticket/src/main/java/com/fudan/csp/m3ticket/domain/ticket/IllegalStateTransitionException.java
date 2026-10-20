package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 非法状态流转（契约 §4 → {@code 409 ILLEGAL_STATE_TRANSITION}）。
 *
 * <p>语义要求（契约 {@code info.description §1}）：表外流转返回本异常，
 * 且<b>状态保持不变、不产生流转日志</b>。因此本异常必须在任何写入之前抛出 ——
 * 调用方拿到异常时，事务里不应有已变更的状态。</p>
 *
 * <p>{@code details} 三类信息与契约 {@code illegalTransition} 示例保持一致：</p>
 * <ul>
 *   <li>{@code currentStatus} —— 当前状态</li>
 *   <li>{@code attemptedAction} —— 被拒绝的动作</li>
 *   <li>{@code allowedFrom} —— 该动作允许从哪些状态发起（告诉调用方"应该怎么做"）</li>
 * </ul>
 */
public class IllegalStateTransitionException extends TicketException {

    private static final int HTTP_CONFLICT = 409;

    private final TicketStatus currentStatus;
    private final TicketAction action;
    private final TicketStatus targetStatus;
    private final Set<TicketStatus> allowedFrom;

    private IllegalStateTransitionException(
            TicketStatus currentStatus,
            TicketAction action,
            TicketStatus targetStatus,
            Set<TicketStatus> allowedFrom) {
        super(
                ErrorCode.ILLEGAL_STATE_TRANSITION,
                HTTP_CONFLICT,
                "工单当前状态为 %s，不允许迁移到 %s".formatted(currentStatus, targetStatus),
                details(currentStatus, action, allowedFrom));
        this.currentStatus = currentStatus;
        this.action = action;
        this.targetStatus = targetStatus;
        this.allowedFrom = allowedFrom;
    }

    public static IllegalStateTransitionException of(TicketStatus currentStatus, TicketAction action) {
        return new IllegalStateTransitionException(
                currentStatus, action, action.targetStatus(), TicketStateMachine.allowedFromStatuses(action));
    }

    private static Map<String, Object> details(
            TicketStatus currentStatus, TicketAction action, Set<TicketStatus> allowedFrom) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("currentStatus", currentStatus);
        details.put("attemptedAction", action);
        details.put("allowedFrom", List.copyOf(allowedFrom));
        return details;
    }

    public TicketStatus getCurrentStatus() {
        return currentStatus;
    }

    public TicketAction getAction() {
        return action;
    }

    public TicketStatus getTargetStatus() {
        return targetStatus;
    }

    public Set<TicketStatus> getAllowedFrom() {
        return allowedFrom;
    }
}
