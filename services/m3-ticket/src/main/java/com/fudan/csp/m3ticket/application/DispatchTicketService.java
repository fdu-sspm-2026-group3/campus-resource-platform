package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.DispatchCommand;
import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.ManagementException;
import com.fudan.csp.m3ticket.domain.ticket.IdempotencyConflictException;
import com.fudan.csp.m3ticket.domain.ticket.IllegalStateTransitionException;
import com.fudan.csp.m3ticket.domain.ticket.ReassignNotAllowedException;
import com.fudan.csp.m3ticket.domain.ticket.TicketAction;
import com.fudan.csp.m3ticket.domain.ticket.TicketNotFoundException;
import com.fudan.csp.m3ticket.domain.ticket.TicketStateChange;
import com.fudan.csp.m3ticket.domain.ticket.TicketStateMachine;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.RecordedTransition;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.TicketRow;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.TransitionEntry;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 派单 / 改派用例（REQ-M3-002）。
 *
 * <p>一个事务内完成：加锁读工单 → 判状态 → 写流转日志 → 更新工单。
 * 日志与工单必须同时成功，否则会出现"状态变了但没有时间线记录"的缺口
 * （REQ-M3-009 要求按日志还原全部流转）。</p>
 *
 * <p><b>幂等判在状态判定之前。</b>契约 §3 要求同键重放返回"首次的结果"，
 * 而首次执行之后工单早已不是当时的初始状态（例如先派单、再改派，
 * 然后客户端重发那个派单请求）。若先判状态，正常重试会被误判成 409 表外流转。</p>
 *
 * <p>派单成功后向相关方发通知（REQ-X-010）：通知只入 outbox，由后台在事务外发出，
 * 失败按退避重试。收件人与模板语义见 {@link TicketNotificationService#dispatched} ——
 * 保留上报人模板，并按本次派单事件向新维修人员入队 TICKET_ASSIGNED。</p>
 */
@Service
public class DispatchTicketService {

    /** 与 {@code ticket_transitions.action} 的取值一致（受 ck_transitions_action 约束）。 */
    private static final String ACTION_REASSIGN = "REASSIGN";

    private final TicketWorkflowRepository repository;
    private final RequestFingerprint fingerprints;
    private final TicketNotificationService notifications;
    private final Clock clock;
    private final TicketAuditService audit;

    public DispatchTicketService(TicketWorkflowRepository repository, RequestFingerprint fingerprints,
            TicketNotificationService notifications, Clock clock, TicketAuditService audit) {
        this.repository = repository;
        this.fingerprints = fingerprints;
        this.notifications = notifications;
        this.clock = clock;
        this.audit = audit;
    }

    @Transactional
    public TicketStateChange dispatch(DispatchCommand command, String idempotencyKey, String rawBody) {
        String fingerprint = fingerprints.of(rawBody);

        Optional<RecordedTransition> recorded = repository.findTransitionByIdempotencyKey(idempotencyKey);
        if (recorded.isPresent()) {
            return replay(recorded.get(), command, fingerprint, idempotencyKey);
        }

        TicketRow ticket = repository.lockById(command.ticketId())
                .orElseThrow(() -> new TicketNotFoundException(command.ticketId()));
        // The first caller can commit while this request waits for the ticket row lock.
        recorded = repository.findTransitionByIdempotencyKey(idempotencyKey);
        if (recorded.isPresent()) return replay(recorded.get(), command, fingerprint, idempotencyKey);
        TicketStatus current = TicketStatus.valueOf(ticket.status());

        PlannedChange planned = plan(command, current);
        Instant now = clock.instant();

        // 先写日志：它带幂等唯一索引，是"这次请求是否已经生效"的唯一裁决点。
        // 并发的同键请求在这里拿到空结果，不会再往下走到 UPDATE。
        Optional<Long> appended = repository.appendTransition(new TransitionEntry(
                ticket.id(), current.name(), planned.targetStatus().name(), planned.action(),
                command.operatorId(), command.note(), now, idempotencyKey, fingerprint));
        if (appended.isEmpty()) {
            RecordedTransition stored = repository.findTransitionByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("幂等键冲突但回读不到流转日志"));
            return replay(stored, command, fingerprint, idempotencyKey);
        }

        apply(ticket, command, current, planned, now);
        // 通知只入队（同一事务），由后台在事务外发出：通知失败不能让派单失败（R-33）
        notifications.dispatched(ticket);
        notifications.assigned(ticket, command.assigneeId(), appended.orElseThrow());
        audit.transition(ticket.id(), planned.action(), now);
        RecordedTransition persisted = repository.findTransitionByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("已写入派单但回读不到首次回执"));
        return new TicketStateChange(ticket.id(), ticket.ticketNo(), planned.targetStatus(),
                persisted.occurredAt(), false);
    }

    /**
     * 判定这次请求允许的动作与目标状态，不合法时在<b>任何写入之前</b>抛出。
     *
     * <p>契约把"派单"和"改派"合成一个端点，但两者前置状态不同：
     * 派单要求 {@code REPORTED}（走状态机），改派要求 {@code DISPATCHED}（状态不变）。</p>
     */
    private static PlannedChange plan(DispatchCommand command, TicketStatus current) {
        if (!command.reassign()) {
            return new PlannedChange(TicketAction.DISPATCH.name(),
                    TicketStateMachine.transit(current, TicketAction.DISPATCH));
        }
        if (current != TicketStatus.DISPATCHED) {
            throw new ReassignNotAllowedException(current);
        }
        return new PlannedChange(ACTION_REASSIGN, current);
    }

    private void apply(TicketRow ticket, DispatchCommand command, TicketStatus current,
            PlannedChange planned, Instant now) {
        boolean reassign = ACTION_REASSIGN.equals(planned.action());
        int updated = reassign
                ? repository.replaceAssignee(ticket.id(), command.assigneeId(), now)
                : repository.markDispatched(ticket.id(), command.assigneeId(), now, current.name());
        if (updated == 1) {
            return;
        }
        // 行锁在手却更新不到：状态在锁外被改动，按表外流转处理并回滚已写的日志
        if (reassign) {
            throw new ReassignNotAllowedException(current);
        }
        throw IllegalStateTransitionException.of(current, TicketAction.DISPATCH);
    }

    /**
     * 幂等回执：指纹、工单、动作三者都相同才算"同键重放"，否则是"同键复用"。
     *
     * <p>动作也要比：同一个键先用于派单、再用于改派时，请求体可能完全一样
     * （只是 {@code reassign} 不同），只比指纹会漏判。</p>
     */
    private TicketStateChange replay(RecordedTransition stored, DispatchCommand command, String fingerprint,
            String idempotencyKey) {
        String expectedAction = command.reassign() ? ACTION_REASSIGN : TicketAction.DISPATCH.name();
        return replay(stored, command.ticketId(), command.operatorId(), expectedAction, fingerprint, idempotencyKey);
    }

    public TicketStateChange replayAuto(long ticketId, long actor, boolean reassign, String key, String rawBody) {
        var stored = repository.findTransitionByIdempotencyKey(key).orElseThrow();
        return replay(stored, ticketId, actor, reassign ? ACTION_REASSIGN : TicketAction.DISPATCH.name(),
                fingerprints.of(rawBody), key);
    }

    private TicketStateChange replay(RecordedTransition stored, long ticketId, long actor, String expectedAction,
            String fingerprint, String idempotencyKey) {
        if (!java.util.Objects.equals(stored.operatorId(), actor)) {
            throw new ManagementException(ErrorCode.FORBIDDEN_MISSING_PERMISSION, 403,
                    "只有原操作主体可以读取幂等回执");
        }
        if (!fingerprint.equals(stored.requestFingerprint())
                || stored.ticketId() != ticketId
                || !expectedAction.equals(stored.action())) {
            throw new IdempotencyConflictException(idempotencyKey, stored.ticketNo());
        }
        return new TicketStateChange(stored.ticketId(), stored.ticketNo(),
                TicketStatus.valueOf(stored.toStatus()), stored.occurredAt(), true);
    }

    /** 一次请求要执行的动作与目标状态。 */
    private record PlannedChange(String action, TicketStatus targetStatus) {
    }
}
