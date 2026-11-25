package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.OutboxAction;
import com.fudan.csp.m3ticket.domain.ticket.TransitionCommand;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome.DownstreamEffect;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * 工单后续动作的用例编排：开工、完工、验收、退回、取消（REQ-M3-003 / 005 / 007）。
 *
 * <p>顺序是契约与 R-14 一起定死的：</p>
 * <ol>
 *   <li>本地事务提交状态和待发请求（{@link TicketTransitionWriter#apply}）</li>
 *   <li>共用 outbox 认领，再调用 M1；未确认则回 202</li>
 * </ol>
 *
 * <p>为什么不能"调用成功再改状态"：M1 的成功可能发生在本地提交之前，
 * 一旦本地失败就会出现"座位已下架、工单还在待接单"的孤儿阻断；
 * 反过来（本地先成功、M1 待补偿）至少 outbox 里有记录，可以人工兜底。
 * 契约 {@code /tickets/{id}:start} 的 description 明确选的是后者。</p>
 *
 * <p>已生效阻断与尚未确认的下架都需要释放，判据由事务内快照决定。</p>
 */
@Service
public class TicketLifecycleService {

    private final TicketTransitionWriter writer;
    private final M3OutboxRepository outbox;
    private final OutboxDispatchService dispatcher;

    public TicketLifecycleService(TicketTransitionWriter writer, M3OutboxRepository outbox,
            OutboxDispatchService dispatcher) {
        this.writer = writer;
        this.outbox = outbox;
        this.dispatcher = dispatcher;
    }

    /** {@code DISPATCHED → IN_REPAIR}，并对教室下架（REQ-M3-003）。 */
    public TransitionOutcome start(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, OutboxAction.BLOCK_ROOM);
    }

    /** {@code IN_REPAIR → COMPLETED}，不碰 M1：恢复发生在验收通过时。 */
    public TransitionOutcome complete(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, null);
    }

    /** {@code COMPLETED → ACCEPTED}，并只释放本工单来源的阻断（REQ-M3-005 / REQ-X-002）。 */
    public TransitionOutcome accept(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, OutboxAction.RELEASE_ROOM);
    }

    /** {@code COMPLETED → IN_REPAIR}：退回不碰 M1，座位仍处于维修下架状态。 */
    public TransitionOutcome reject(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, null);
    }

    /** {@code REPORTED | DISPATCHED → CANCELLED}；此前已下架则必须释放（REQ-M3-007）。 */
    public TransitionOutcome cancel(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, OutboxAction.RELEASE_ROOM);
    }

    /**
     * 本地事务 → 外部写回 → 按结果决定 200 还是 202。
     *
     * @param action 查询本事务写入的待发任务；{@code null} 表示没有 M1 动作
     */
    private TransitionOutcome execute(TransitionCommand command, String idempotencyKey, String rawBody,
            OutboxAction action) {
        TicketTransitionWriter.Applied applied = writer.apply(command, idempotencyKey, rawBody);

        var state = action == null ? Optional.<M3OutboxRepository.WritebackState>empty()
                : outbox.findWriteback(applied.ticketId(), action);
        if (state.isEmpty() || applied.alreadyProcessed() && "SENT".equals(state.get().status())) {
            return new TransitionOutcome(applied.ticketId(), applied.ticketNo(), applied.status(),
                    applied.occurredAt(), applied.alreadyProcessed(), null, null);
        }

        DownstreamEffect effect = dispatcher.dispatchInitial(state.get().id());
        if (effect != null) {
            return new TransitionOutcome(applied.ticketId(), applied.ticketNo(), applied.status(),
                    applied.occurredAt(), applied.alreadyProcessed(), effect, null);
        }
        if (outbox.findWriteback(applied.ticketId(), action).filter(row -> "SENT".equals(row.status())).isPresent()) {
            return new TransitionOutcome(applied.ticketId(), applied.ticketNo(), applied.status(),
                    applied.occurredAt(), applied.alreadyProcessed(), null, null);
        }
        return new TransitionOutcome(applied.ticketId(), applied.ticketNo(), applied.status(),
                applied.occurredAt(), applied.alreadyProcessed(),
                new DownstreamEffect(action.asDownstream(), false, null, null, List.of()), state.get().id());
    }

}
