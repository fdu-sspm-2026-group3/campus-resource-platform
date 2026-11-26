package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import com.fudan.csp.m3ticket.domain.ticket.IdempotencyConflictException;
import com.fudan.csp.m3ticket.domain.ticket.IllegalStateTransitionException;
import com.fudan.csp.m3ticket.domain.ticket.NotAssigneeException;
import com.fudan.csp.m3ticket.domain.ticket.NotReporterException;
import com.fudan.csp.m3ticket.domain.ticket.OutboxAction;
import com.fudan.csp.m3ticket.domain.ticket.RepairNoteRequiredException;
import com.fudan.csp.m3ticket.domain.ticket.TicketAction;
import com.fudan.csp.m3ticket.domain.ticket.TicketNotFoundException;
import com.fudan.csp.m3ticket.domain.ticket.TicketStateMachine;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.domain.ticket.TransitionCommand;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.RecordedTransition;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.TicketRow;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.TransitionEntry;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 状态迁移的<b>事务内</b>部分：幂等回读 → 行锁读单 → 关系校验 → 状态机判定 →
 * 写流转日志 → 推进状态。
 *
 * <p>单独成类而不是塞进用例服务，是因为外部调用必须在<b>事务外</b>（R-14）：
 * 本类原子保存状态和待发请求，用例服务提交后才调 M1。
 * 若把它们放在同一个 {@code @Transactional} 方法里，M1 的超时会一直占着数据库连接直到超时。</p>
 *
 * <p>与派单一样，<b>幂等判定在状态判定之前</b>：同键重放要返回首次结果，
 * 而首次执行后工单早已不是当时的起始状态。</p>
 */
@Component
public class TicketTransitionWriter {

    private final TicketWorkflowRepository repository;
    private final M3OutboxRepository outbox;
    private final RequestFingerprint fingerprints;
    private final TicketNotificationService notifications;
    private final Clock clock;
    private final TicketAuditService audit;

    public TicketTransitionWriter(TicketWorkflowRepository repository, M3OutboxRepository outbox,
            RequestFingerprint fingerprints, TicketNotificationService notifications, Clock clock, TicketAuditService audit) {
        this.repository = repository;
        this.outbox = outbox;
        this.fingerprints = fingerprints;
        this.notifications = notifications;
        this.clock = clock;
        this.audit = audit;
    }

    /**
     * 执行一次迁移。
     *
     * @param rawBody 请求体原文，用于幂等指纹（无请求体时传空对象序列化结果）
     */
    @Transactional
    public Applied apply(TransitionCommand command, String idempotencyKey, String rawBody) {
        String fingerprint = fingerprints.of(rawBody);

        Optional<RecordedTransition> recorded = repository.findTransitionByIdempotencyKey(idempotencyKey);
        if (recorded.isPresent()) {
            return replay(recorded.get(), command, fingerprint, idempotencyKey);
        }

        TicketRow ticket = repository.lockById(command.ticketId())
                .orElseThrow(() -> new TicketNotFoundException(command.ticketId()));
        recorded = repository.findTransitionByIdempotencyKey(idempotencyKey);
        if (recorded.isPresent()) return replay(recorded.get(), command, fingerprint, idempotencyKey);
        TicketStatus current = TicketStatus.valueOf(ticket.status());

        requireRelation(ticket, command);
        requireNote(command);

        TicketStatus target = TicketStateMachine.transit(current, command.action());
        Instant now = clock.instant();

        Optional<Long> appended = repository.appendTransition(new TransitionEntry(
                ticket.id(), current.name(), target.name(), command.action().name(),
                command.operatorId(), command.note(), now, idempotencyKey, fingerprint));
        if (appended.isEmpty()) {
            RecordedTransition stored = repository.findTransitionByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("幂等键冲突但回读不到流转日志"));
            return replay(stored, command, fingerprint, idempotencyKey);
        }

        int updated = repository.advance(ticket.id(), current.name(), target.name(), now,
                command.action() == TicketAction.COMPLETE ? command.note() : null);
        if (updated != 1) {
            // 行锁在手却更新不到：状态在锁外被改动，按表外流转处理并回滚已写的日志
            throw IllegalStateTransitionException.of(current, command.action());
        }

        DownstreamAction action = switch (command.action()) {
            case START -> ticket.roomBlockActive() ? null : DownstreamAction.BLOCK_ROOM;
            case ACCEPT, CANCEL -> ticket.roomBlockActive()
                    || outbox.findWriteback(ticket.id(), OutboxAction.BLOCK_ROOM)
                            .filter(state -> !"SENT".equals(state.status())).isPresent()
                    ? DownstreamAction.RELEASE_ROOM : null;
            default -> null;
        };
        if (action != null) {
            RoomWriteback request = RoomWriteback.of(action, ticket.ticketNo(), ticket.roomId(), command.operatorId());
            outbox.enqueue(ticket.id(), OutboxAction.valueOf(action.name()), null, request.toPayload(), null, now);
        }
        if (command.action() == TicketAction.ACCEPT || command.action() == TicketAction.REJECT) {
            notifications.acceptance(ticket, command.action() == TicketAction.ACCEPT, command.note(), appended.orElseThrow());
        }
        audit.transition(ticket.id(), command.action().name(), now);
        RecordedTransition persisted = repository.findTransitionByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("已写入流转但回读不到首次回执"));
        return new Applied(ticket.id(), ticket.ticketNo(), target, persisted.occurredAt(), false);
    }

    /**
     * 关系校验：开工 / 完工只有被派维修人员本人能做，验收 / 退回 / 取消只有上报人能做。
     *
     * <p>这是资源级关系而不是权限码（契约 §5 的 {@code x-required-relation}）：
     * d-identity 的 {@code /authorize} 判不出"是不是我这单"。</p>
     */
    private static void requireRelation(TicketRow ticket, TransitionCommand command) {
        switch (command.action()) {
            case START, COMPLETE -> {
                if (ticket.assigneeId() == null || ticket.assigneeId() != command.operatorId()) {
                    throw new NotAssigneeException(ticket.id(), command.operatorId());
                }
            }
            case ACCEPT, REJECT, CANCEL -> {
                if (ticket.reporterId() != command.operatorId()) {
                    throw new NotReporterException(ticket.id(), command.operatorId());
                }
            }
            default -> {
                // 派单由 DispatchTicketService 负责，不进本类
            }
        }
    }

    /**
     * 完工必须有维修说明。
     *
     * <p>Bean Validation 已在接口层拦 {@code minLength}，但本类也要判：
     * 用例服务会被后台补偿、管理工具调用，不能只靠 HTTP 层。
     * 缺失时抛契约登记的 {@code 400 REPAIR_NOTE_REQUIRED}，而不是让 DB 约束以 500 漏出。</p>
     */
    private static void requireNote(TransitionCommand command) {
        if (command.action() == TicketAction.COMPLETE
                && (command.note() == null || command.note().trim().length() < 5)) {
            throw new RepairNoteRequiredException();
        }
    }

    /** 幂等回执：指纹、工单、动作三者都相同才算"同键重放"，否则是"同键复用"。 */
    private Applied replay(RecordedTransition stored, TransitionCommand command, String fingerprint,
            String idempotencyKey) {
        if (!java.util.Objects.equals(stored.operatorId(), command.operatorId())) {
            if (command.action() == TicketAction.START || command.action() == TicketAction.COMPLETE) {
                throw new NotAssigneeException(command.ticketId(), command.operatorId());
            }
            throw new NotReporterException(command.ticketId(), command.operatorId());
        }
        if (!fingerprint.equals(stored.requestFingerprint())
                || stored.ticketId() != command.ticketId()
                || !stored.action().equals(command.action().name())) {
            throw new IdempotencyConflictException(idempotencyKey, stored.ticketNo());
        }
        return new Applied(stored.ticketId(), stored.ticketNo(), TicketStatus.valueOf(stored.toStatus()),
                stored.occurredAt(), true);
    }

    /**
     * 一次迁移的执行结果。
     *
     */
    public record Applied(
            long ticketId,
            String ticketNo,
            TicketStatus status,
            Instant occurredAt,
            boolean alreadyProcessed) {
    }
}
