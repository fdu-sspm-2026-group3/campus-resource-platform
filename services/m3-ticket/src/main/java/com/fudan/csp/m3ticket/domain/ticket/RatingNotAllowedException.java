package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 当前状态不允许评价：{@code 409 ILLEGAL_STATE_TRANSITION}（契约 {@code /tickets/{id}/rating}）。
 *
 * <p>为什么不用 {@link IllegalStateTransitionException}：那个类按
 * {@link TicketAction} 组织，而"评价"不是状态迁移动作（状态不变），
 * 塞进枚举会污染状态机表（{@code TicketStateMachine} 的执行副本会多出一条假迁移）。
 * 错误码仍是已登记的那一个，只是 details 换成评价场景的字段。</p>
 */
public class RatingNotAllowedException extends TicketException {

    private static final int HTTP_CONFLICT = 409;

    public RatingNotAllowedException(TicketStatus currentStatus) {
        super(ErrorCode.ILLEGAL_STATE_TRANSITION, HTTP_CONFLICT,
                "只有已验收（ACCEPTED）的工单可以评价，当前状态为 " + currentStatus,
                details(currentStatus));
    }

    private static Map<String, Object> details(TicketStatus currentStatus) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("currentStatus", currentStatus);
        details.put("attemptedAction", "RATE");
        details.put("requiredStatus", TicketStatus.ACCEPTED);
        return details;
    }
}
