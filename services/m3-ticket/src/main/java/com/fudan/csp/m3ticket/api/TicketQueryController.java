package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.OutboxQueryService;
import com.fudan.csp.m3ticket.application.TicketQueryService;
import com.fudan.csp.m3ticket.application.StartImpactService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * M3 工单查询接口：列表、详情、时间线（契约 {@code listTickets} / {@code getTicket} /
 * {@code getTicketTimeline}）。
 *
 * <p>与写接口分开成两个控制器：查询没有幂等键、没有事务写、
 * 也没有 202 语义，混在一起会让"这段代码是否会改数据"需要逐行确认。</p>
 */
@RestController
@RequestMapping("/api/m3/v1")
public class TicketQueryController {

    private final TicketQueryService queries;
    private final OutboxQueryService outboxQueries;
    private final StartImpactService impact;

    public TicketQueryController(TicketQueryService queries, OutboxQueryService outboxQueries, StartImpactService impact) {
        this.queries = queries;
        this.outboxQueries = outboxQueries;
        this.impact = impact;
    }

    /**
     * 工单列表与筛选（REQ-M3-010）。
     *
     * <p>{@code assigneeId} / {@code reporterId} 只在管理员视角生效，
     * 其余角色会被忽略而不是报错 —— 契约写的是"其他角色忽略"。</p>
     */
    @GetMapping("/tickets")
    public TicketPageResponse list(
            @RequestParam(value = "status", required = false) List<String> status,
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "assigneeId", required = false) Long assigneeId,
            @RequestParam(value = "reporterId", required = false) Long reporterId,
            @RequestParam(value = "from", required = false) OffsetDateTime from,
            @RequestParam(value = "to", required = false) OffsetDateTime to,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(defaultValue = "related") String ownScope,
            @AuthenticationPrincipal Jwt jwt) {

        return TicketPageResponse.from(queries.list(
                ApiGuards.currentUserId(jwt), ApiGuards.isAdmin(jwt), status, category,
                assigneeId, reporterId,
                from == null ? null : from.toInstant(),
                to == null ? null : to.toInstant(),
                page, size, ownScope));
    }

    /** 工单详情；非相关方返回 403（契约明确要求不返回 404）。 */
    @GetMapping("/tickets/{id}")
    public TicketDetailResponse detail(
            @PathVariable("id") long ticketId,
            @AuthenticationPrincipal Jwt jwt) {

        return TicketDetailResponse.from(queries.detail(ticketId, ApiGuards.currentUserId(jwt),
                ApiGuards.isAdmin(jwt)));
    }

    @GetMapping("/tickets/{id}/start-impact")
    public StartImpactService.Impact startImpact(@PathVariable("id") long id,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return impact.preview(id, ApiGuards.currentUserId(jwt), (String) request.getAttribute("traceId"));
    }

    /** 流转时间线，用于还原完整过程（REQ-M3-009）。 */
    @GetMapping("/tickets/{id}/timeline")
    public TicketTimelineResponse timeline(
            @PathVariable("id") long ticketId,
            @AuthenticationPrincipal Jwt jwt) {

        return TicketTimelineResponse.from(queries.timeline(ticketId, ApiGuards.currentUserId(jwt),
                ApiGuards.isAdmin(jwt)));
    }

    /**
     * 待补偿的外发记录（REQ-X-007 / GAP-053）。
     *
     * <p>路径是 {@code /outbox} 而不是 {@code /tickets/outbox}：它是另一类资源
     * （外发记录，不是工单），挂在 {@code /tickets} 下会与 {@code /tickets/{id}}
     * 形成"看起来能当 id 用的字面段"，契约与路由都要额外解释。</p>
     *
     * <p>权限由服务层判（{@code TICKET_MANAGE}），控制器只负责取参数与转时区。</p>
     */
    @GetMapping("/outbox")
    public OutboxPageResponse outbox(
            @RequestParam(value = "status", required = false) List<String> status,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @AuthenticationPrincipal Jwt jwt) {

        return OutboxPageResponse.from(
                outboxQueries.list(ApiGuards.isAdmin(jwt), status, limit));
    }
}
