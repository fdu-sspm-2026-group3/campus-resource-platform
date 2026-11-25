package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 操作人不是该工单的被派维修人员：{@code 403 NOT_ASSIGNEE}（契约 {@code x-required-relation: assignee}）。
 *
 * <p>这是<b>资源级关系</b>而不是权限码：d-identity 的 {@code /authorize} 只接受
 * permission + resource，判不出"是不是我这单"，只能由本服务按 {@code assignee_id} 比对。
 * 契约 §5 已就此写入 {@code x-required-relation} 标注。</p>
 *
 * <p>返回 403 而不是 404：调用方本就知道这张单存在（否则会先拿到 404），
 * 这里要表达的是"你不能操作它"。</p>
 */
public class NotAssigneeException extends TicketException {

    private static final int HTTP_FORBIDDEN = 403;

    public NotAssigneeException(long ticketId, long operatorId) {
        super(ErrorCode.NOT_ASSIGNEE, HTTP_FORBIDDEN,
                "只有被派维修人员本人可以执行该操作",
                Map.of("ticketId", ticketId, "operatorId", operatorId, "requiredRelation", "assignee"));
    }
}
