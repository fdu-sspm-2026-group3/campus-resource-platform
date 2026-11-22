package com.fudan.csp.m3ticket.domain.ticket;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.TicketException;
import java.util.Map;

/**
 * 管理端操作缺少 {@code TICKET_MANAGE}：{@code 403 FORBIDDEN_MISSING_PERMISSION}。
 *
 * <p>与 {@link TicketAccessDeniedException} 分开是因为<b>拒绝的理由不同</b>：
 * 那条是"这张单不归你看"（资源级关系），这条是"你没有这个权限码"（功能级）。
 * 混用一个异常会让日志里分不清"越权看别人的单"和"没资格进管理端"，
 * 而这两件事在权限配置上的修法完全不同（前者要改数据关系归属，后者要发权限）。</p>
 *
 * <p>{@code TICKET_MANAGE} 尚未在 d-identity 登记（docs/05 GAP-054），
 * 因此当前<b>没有任何请求能通过</b>——这是刻意的 fail-closed：
 * 与其让"没配权限"变成"人人都是管理员"，不如让管理端暂时不可用。</p>
 */
public class TicketManageRequiredException extends TicketException {

    private static final int HTTP_FORBIDDEN = 403;

    public TicketManageRequiredException(String operation) {
        super(ErrorCode.FORBIDDEN_MISSING_PERMISSION, HTTP_FORBIDDEN,
                "需要 TICKET_MANAGE 权限",
                Map.of("requiredPermission", "TICKET_MANAGE", "operation", operation));
    }
}
