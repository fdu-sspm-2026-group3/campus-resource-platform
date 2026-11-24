package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 改派只允许发生在 {@code DISPATCHED} 状态：{@code 409 ILLEGAL_STATE_TRANSITION}。
 *
 * <p>错误码与"表外流转"共用：对调用方而言都是"当前状态不允许这个动作"。
 * 但 {@link IllegalStateTransitionException} 的 {@code attemptedAction} 只能取
 * {@link TicketAction} 的枚举值，而改派<b>不是</b>状态迁移动作（不改变状态，
 * 见 {@code ticket_transitions.ck_transitions_status_changed}），因此单独成型，
 * 并把 {@code allowedFrom} 固定为 {@code [DISPATCHED]} —— 告诉调用方"先把单派出去再改派"。</p>
 */
public class ReassignNotAllowedException extends TicketException {

    private static final int HTTP_CONFLICT = 409;

    /** 契约 §3 里的动作名，与 {@code ticket_transitions.action} 的取值一致。 */
    private static final String ACTION = "REASSIGN";

    public ReassignNotAllowedException(TicketStatus currentStatus) {
        super(ErrorCode.ILLEGAL_STATE_TRANSITION, HTTP_CONFLICT,
                "工单当前状态为 %s，只有 %s 状态可以改派".formatted(currentStatus, TicketStatus.DISPATCHED),
                details(currentStatus));
    }

    private static Map<String, Object> details(TicketStatus currentStatus) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("currentStatus", currentStatus);
        details.put("attemptedAction", ACTION);
        details.put("allowedFrom", List.of(TicketStatus.DISPATCHED));
        return details;
    }
}
