package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import com.fudan.csp.m3ticket.domain.ticket.DownstreamUnavailableException;
import com.fudan.csp.m3ticket.domain.ticket.RoomBlockPort;
import com.fudan.csp.m3ticket.domain.ticket.TicketAction;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.domain.ticket.TransitionCommand;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome;
import com.fudan.csp.m3ticket.domain.ticket.TransitionOutcome.DownstreamEffect;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 工单后续动作的用例编排：开工、完工、验收、退回、取消（REQ-M3-003 / 005 / 007）。
 *
 * <p>顺序是契约与 R-14 一起定死的：</p>
 * <ol>
 *   <li>本地事务提交状态（{@link TicketTransitionWriter#apply}）</li>
 *   <li>再调用 M1 —— 调用失败不回滚本地，而是落 outbox 并回 202</li>
 * </ol>
 *
 * <p>为什么不能"调用成功再改状态"：M1 的成功可能发生在本地提交之前，
 * 一旦本地失败就会出现"座位已下架、工单还在待接单"的孤儿阻断；
 * 反过来（本地先成功、M1 待补偿）至少 outbox 里有记录，可以人工兜底。
 * 契约 {@code /tickets/{id}:start} 的 description 明确选的是后者。</p>
 *
 * <p>哪一步要调 M1 由<b>数据</b>决定而不是由状态推断：开工看"是否已有生效阻断"，
 * 取消看同一列 —— 契约 {@code :cancel} 原文写的判据是 {@code roomBlockActive}。</p>
 */
@Service
public class TicketLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(TicketLifecycleService.class);

    private final TicketTransitionWriter writer;
    private final RoomBlockPort roomBlocks;

    public TicketLifecycleService(TicketTransitionWriter writer, RoomBlockPort roomBlocks) {
        this.writer = writer;
        this.roomBlocks = roomBlocks;
    }

    /** {@code DISPATCHED → IN_REPAIR}，并对教室下架（REQ-M3-003）。 */
    public TransitionOutcome start(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, applied -> applied.roomBlockWasActive()
                ? null
                : DownstreamAction.BLOCK_ROOM);
    }

    /** {@code IN_REPAIR → COMPLETED}，不碰 M1：恢复发生在验收通过时。 */
    public TransitionOutcome complete(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, applied -> null);
    }

    /** {@code COMPLETED → ACCEPTED}，并只释放本工单来源的阻断（REQ-M3-005 / REQ-X-002）。 */
    public TransitionOutcome accept(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, applied -> applied.roomBlockWasActive()
                ? DownstreamAction.RELEASE_ROOM
                : null);
    }

    /** {@code COMPLETED → IN_REPAIR}：退回不碰 M1，座位仍处于维修下架状态。 */
    public TransitionOutcome reject(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, applied -> null);
    }

    /** {@code REPORTED | DISPATCHED → CANCELLED}；此前已下架则必须释放（REQ-M3-007）。 */
    public TransitionOutcome cancel(TransitionCommand command, String idempotencyKey, String rawBody) {
        return execute(command, idempotencyKey, rawBody, applied -> applied.roomBlockWasActive()
                ? DownstreamAction.RELEASE_ROOM
                : null);
    }

    /**
     * 本地事务 → 外部写回 → 按结果决定 200 还是 202。
     *
     * @param sideEffect 由迁移前的数据决定要不要调 M1；{@code null} 表示不调
     */
    private TransitionOutcome execute(TransitionCommand command, String idempotencyKey, String rawBody,
            SideEffectRule sideEffect) {
        TicketTransitionWriter.Applied applied = writer.apply(command, idempotencyKey, rawBody);

        DownstreamAction action = applied.alreadyProcessed() ? null : sideEffect.decide(applied);
        if (action == null) {
            return new TransitionOutcome(applied.ticketId(), applied.ticketNo(), applied.status(),
                    applied.occurredAt(), applied.alreadyProcessed(), null, null);
        }

        String reason = reasonFor(action, applied);
        try {
            DownstreamEffect effect = callM1(action, applied, reason, command.operatorId());
            writer.markRoomBlockActive(applied.ticketId(), action == DownstreamAction.BLOCK_ROOM);
            return new TransitionOutcome(applied.ticketId(), applied.ticketNo(), applied.status(),
                    applied.occurredAt(), false, effect, null);
        } catch (DownstreamUnavailableException e) {
            log.warn("M1 写回失败，已进入补偿队列：工单 {} 动作 {}", applied.ticketNo(), action, e);
            long outboxId = writer.enqueue(action, applied.ticketId(), e.getMessage());
            DownstreamEffect effect = new DownstreamEffect(action, false, null, null, List.of());
            return new TransitionOutcome(applied.ticketId(), applied.ticketNo(), applied.status(),
                    applied.occurredAt(), false, effect, outboxId);
        }
    }

    private DownstreamEffect callM1(DownstreamAction action, TicketTransitionWriter.Applied applied,
            String reason, long operatorId) {
        if (action == DownstreamAction.BLOCK_ROOM) {
            RoomBlockPort.BlockResult result = roomBlocks.block(applied.ticketId(), applied.roomId(),
                    reason, operatorId);
            return new DownstreamEffect(action, true, result.affectedSeatCount(), null, List.of());
        }
        RoomBlockPort.ReleaseResult result = roomBlocks.release(applied.ticketId(), reason);
        return new DownstreamEffect(action, true, null, result.restoredSeatCount(),
                result.stillBlockedSeats());
    }

    private static String reasonFor(DownstreamAction action, TicketTransitionWriter.Applied applied) {
        return action == DownstreamAction.BLOCK_ROOM
                ? "工单 " + applied.ticketNo() + " 维修中，整室下架"
                : "工单 " + applied.ticketNo() + " 结束维修，恢复座位";
    }

    /** 写回失败时 202 响应体的 details，与契约 {@code DownstreamSyncPendingResponse} 对齐。 */
    public static Map<String, Object> pendingDetails(TransitionOutcome outcome) {
        return Map.of(
                "ticketId", outcome.ticketId(),
                "status", outcome.status().name(),
                "pendingAction", outcome.downstream().action().name(),
                "outboxId", outcome.outboxId());
    }

    /** 由迁移前的工单数据决定这一步要不要调 M1；返回 {@code null} 表示不调。 */
    @FunctionalInterface
    private interface SideEffectRule {
        DownstreamAction decide(TicketTransitionWriter.Applied applied);
    }

    /** 供接口层判断"这个动作要求什么关系"，仅用于文档式断言。 */
    public static boolean requiresAssignee(TicketAction action) {
        return action == TicketAction.START || action == TicketAction.COMPLETE;
    }

    /** 终态集合，供查询层判断是否还要展示操作按钮。 */
    public static boolean isTerminal(TicketStatus status) {
        return status.isTerminal();
    }
}
