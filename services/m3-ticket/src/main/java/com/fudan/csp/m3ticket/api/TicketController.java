package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.application.DispatchTicketService;
import com.fudan.csp.m3ticket.application.ReportTicketService;
import com.fudan.csp.m3ticket.domain.ticket.DispatchCommand;
import com.fudan.csp.m3ticket.domain.ticket.ReportTicketCommand;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * M3 工单接口（基础路径 {@code /api/m3/v1}，见契约 {@code servers}）。
 *
 * <p>所有写接口都要求有效 JWT + {@code Idempotency-Key}（契约 §3 / R-12）。
 * 操作人一律取自令牌主体，不接受请求体传入 —— 否则任何登录用户都能以他人名义操作。</p>
 *
 * <p>契约给这些接口标注了 {@code x-required-permission}（{@code TICKET_REPORT} /
 * {@code TICKET_DISPATCH} 等）。本服务目前只做认证、不做授权判定：权限码需先在
 * d-identity 登记，否则联调时所有请求都会被判 403。授权接入在权限码发布后统一开启。</p>
 */
@RestController
@RequestMapping("/api/m3/v1")
public class TicketController {

    private final ReportTicketService reportService;
    private final DispatchTicketService dispatchService;
    private final ObjectMapper json;

    public TicketController(ReportTicketService reportService, DispatchTicketService dispatchService,
            ObjectMapper json) {
        this.reportService = reportService;
        this.dispatchService = dispatchService;
        this.json = json;
    }

    /**
     * 上报故障（REQ-M3-001）。
     *
     * <p>上报人取自 JWT 的 {@code sub}，<b>不接受</b>请求体传入 ——
     * 否则任何人都能以他人名义报修（契约 §5）。</p>
     */
    @PostMapping("/tickets")
    @ResponseStatus(HttpStatus.CREATED)
    public TicketCreatedResponse report(
            @Valid @RequestBody ReportTicketRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        ReportTicketCommand command = new ReportTicketCommand(
                ApiGuards.currentUserId(jwt),
                request.roomId(),
                request.seatId(),
                request.category(),
                request.description(),
                request.images(),
                request.contactPhone());
        return TicketCreatedResponse.from(reportService.report(
                command, idempotencyKey, ApiGuards.serialize(json, request)));
    }

    /**
     * 派单 / 改派（REQ-M3-002）。
     *
     * <p>路径里的冒号是契约的写法（{@code /tickets/{id}:dispatch}），
     * 用来在一张工单上表达多种动作，而不是把它们塞进请求体由服务端猜测。</p>
     */
    @PostMapping("/tickets/{id}:dispatch")
    public TicketStateChangeResponse dispatch(
            @PathVariable("id") long ticketId,
            @Valid @RequestBody DispatchTicketRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        DispatchCommand command = new DispatchCommand(
                ticketId,
                request.assigneeId(),
                request.note(),
                request.reassignRequested(),
                ApiGuards.currentUserId(jwt));
        return TicketStateChangeResponse.from(dispatchService.dispatch(
                command, idempotencyKey, ApiGuards.serialize(json, request)));
    }
}
