package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.application.DispatchTicketService;
import com.fudan.csp.m3ticket.application.RateTicketService;
import com.fudan.csp.m3ticket.application.ReportTicketService;
import com.fudan.csp.m3ticket.application.TicketLifecycleService;
import com.fudan.csp.m3ticket.domain.ticket.DispatchCommand;
import com.fudan.csp.m3ticket.domain.ticket.ReportTicketCommand;
import com.fudan.csp.m3ticket.domain.ticket.TicketAction;
import com.fudan.csp.m3ticket.domain.ticket.TransitionCommand;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
 * M3 工单写接口（基础路径 {@code /api/m3/v1}，见契约 {@code servers}）。
 *
 * <p>所有写接口都要求有效 JWT + {@code Idempotency-Key}（契约 §3 / R-12）。
 * 操作人一律取自令牌主体，不接受请求体传入 —— 否则任何登录用户都能以他人名义操作。</p>
 *
 * <p>契约给这些接口标注了 {@code x-required-permission}（{@code TICKET_REPORT} /
 * {@code TICKET_DISPATCH} / {@code TICKET_REPAIR}）。本服务目前只做认证、不做权限码判定：
 * 权限码需先在 d-identity 登记，否则联调时所有请求都会被判 403。
 * <b>但资源级关系（是不是我这单）已经强制校验</b> —— 那不需要身份服务，见
 * {@code TicketTransitionWriter#requireRelation}。</p>
 */
@RestController
@RequestMapping("/api/m3/v1")
public class TicketController {

    private final ReportTicketService reportService;
    private final DispatchTicketService dispatchService;
    private final TicketLifecycleService lifecycleService;
    private final RateTicketService rateService;
    private final ObjectMapper json;

    public TicketController(ReportTicketService reportService, DispatchTicketService dispatchService,
            TicketLifecycleService lifecycleService, RateTicketService rateService, ObjectMapper json) {
        this.reportService = reportService;
        this.dispatchService = dispatchService;
        this.lifecycleService = lifecycleService;
        this.rateService = rateService;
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

    /** 开工：{@code DISPATCHED → IN_REPAIR}，并触发 M1 整室下架（REQ-M3-003）。 */
    @PostMapping("/tickets/{id}:start")
    public ResponseEntity<Object> start(
            @PathVariable("id") long ticketId,
            @Valid @RequestBody(required = false) StartRepairRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        TransitionCommand command = new TransitionCommand(ticketId, ApiGuards.currentUserId(jwt),
                TicketAction.START, request == null ? null : request.note());
        return respond(lifecycleService.start(command, idempotencyKey, body(request)));
    }

    /** 完工：{@code IN_REPAIR → COMPLETED}，维修说明必填（REQ-M3-005）。 */
    @PostMapping("/tickets/{id}:complete")
    public ResponseEntity<Object> complete(
            @PathVariable("id") long ticketId,
            @Valid @RequestBody CompleteRepairRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        TransitionCommand command = new TransitionCommand(ticketId, ApiGuards.currentUserId(jwt),
                TicketAction.COMPLETE, request.repairNote());
        return respond(lifecycleService.complete(command, idempotencyKey, body(request)));
    }

    /** 验收通过：{@code COMPLETED → ACCEPTED}，并释放本工单的座位阻断（REQ-M3-005）。 */
    @PostMapping("/tickets/{id}:accept")
    public ResponseEntity<Object> accept(
            @PathVariable("id") long ticketId,
            @Valid @RequestBody(required = false) AcceptRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        TransitionCommand command = new TransitionCommand(ticketId, ApiGuards.currentUserId(jwt),
                TicketAction.ACCEPT, request == null ? null : request.note());
        return respond(lifecycleService.accept(command, idempotencyKey, body(request)));
    }

    /** 验收不通过：{@code COMPLETED → IN_REPAIR}，不碰 M1（座位仍在下架中）。 */
    @PostMapping("/tickets/{id}:reject")
    public ResponseEntity<Object> reject(
            @PathVariable("id") long ticketId,
            @Valid @RequestBody RejectAcceptanceRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        TransitionCommand command = new TransitionCommand(ticketId, ApiGuards.currentUserId(jwt),
                TicketAction.REJECT, request.reason());
        return respond(lifecycleService.reject(command, idempotencyKey, body(request)));
    }

    /** 取消：仅 {@code REPORTED} / {@code DISPATCHED}；已下架则必须释放（REQ-M3-007）。 */
    @PostMapping("/tickets/{id}:cancel")
    public ResponseEntity<Object> cancel(
            @PathVariable("id") long ticketId,
            @Valid @RequestBody(required = false) CancelRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        TransitionCommand command = new TransitionCommand(ticketId, ApiGuards.currentUserId(jwt),
                TicketAction.CANCEL, request == null ? null : request.reason());
        return respond(lifecycleService.cancel(command, idempotencyKey, body(request)));
    }

    /** 评价：仅 {@code ACCEPTED}、仅上报人、每单一次（REQ-M3-006）。 */
    @PostMapping("/tickets/{id}/rating")
    @ResponseStatus(HttpStatus.CREATED)
    public RatingResponse rate(
            @PathVariable("id") long ticketId,
            @Valid @RequestBody RatingRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        ApiGuards.requireValidKey(idempotencyKey);
        return RatingResponse.from(rateService.rate(ticketId, ApiGuards.currentUserId(jwt),
                request.score(), request.comment(), idempotencyKey, body(request)));
    }

    /**
     * 200 还是 202 由"写回是否完成"决定，而不是由状态决定。
     *
     * <p>本地状态已经提交成功，所以 202 不是失败：调用方不该重试这个接口
     * （重试只会拿到幂等回执，仍然不知道座位下架了没有），
     * 而应查询工单或等后台补偿（契约 {@code DownstreamSyncPending}）。</p>
     */
    private ResponseEntity<Object> respond(TransitionOutcome outcome) {
        if (outcome.downstreamPending()) {
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(DownstreamSyncPendingResponse.of(outcome, null));
        }
        return ResponseEntity.ok(TicketStateChangeResponse.from(outcome));
    }

    /** 可选请求体的指纹来源：缺省用空对象，保证"带 {} 与不带"视为同一份请求。 */
    private String body(Object request) {
        return request == null ? "{}" : ApiGuards.serialize(json, request);
    }
}
