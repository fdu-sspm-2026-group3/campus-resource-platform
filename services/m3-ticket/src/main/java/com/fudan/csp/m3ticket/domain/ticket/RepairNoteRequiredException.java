package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 完工缺少维修说明：{@code 400 REPAIR_NOTE_REQUIRED}（契约 {@code /tickets/{id}:complete}）。
 *
 * <p>单独一个码而不是笼统的 {@code INVALID_ARGUMENT}：前端要据此把焦点放到
 * "维修说明"输入框，而不是弹一条"参数错误"。契约 §6 已登记该码。</p>
 *
 * <p>注意 DB 侧也有 {@code ck_tickets_done_has_repair_note}：那道约束是最后兜底，
 * 若没有本异常，违规会以 500 的形式漏出去。</p>
 */
public class RepairNoteRequiredException extends TicketException {

    private static final int HTTP_BAD_REQUEST = 400;

    public RepairNoteRequiredException() {
        super(ErrorCode.REPAIR_NOTE_REQUIRED, HTTP_BAD_REQUEST,
                "完工必须填写维修说明（5~2000 字）", Map.of("field", "repairNote"));
    }
}
