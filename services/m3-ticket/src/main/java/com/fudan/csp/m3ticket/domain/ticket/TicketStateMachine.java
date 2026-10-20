package com.fudan.csp.m3ticket.domain.ticket;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 工单状态机（REQ-M3-008）。
 *
 * <p>唯一真源是 {@code contracts/m3-ticket.v1.yaml} 的 {@code info.description §1} 状态机表；
 * 本类是它的<b>可执行副本</b>，两者不一致时以契约为准并修改本类。下表之外的任何流转
 * 一律抛 {@link IllegalStateTransitionException}，状态保持不变。</p>
 *
 * <p>设计约束：</p>
 * <ul>
 *   <li>纯函数、无状态、无 IO —— 因此不需要 Spring Bean，也不需要注入 {@code Clock}（R-21）</li>
 *   <li>{@code ALLOWED} 为不可变表，避免调用方误改导致"运行期规则漂移"</li>
 *   <li>终态在表中显式登记为空集，而不是靠"查不到就拒绝"隐式实现 ——
 *       这样新增状态时漏登记会立刻暴露，而不是被当成终态</li>
 * </ul>
 */
public final class TicketStateMachine {

    private static final Map<TicketStatus, Set<TicketAction>> ALLOWED;

    static {
        Map<TicketStatus, Set<TicketAction>> table = new EnumMap<>(TicketStatus.class);
        table.put(TicketStatus.REPORTED, EnumSet.of(TicketAction.DISPATCH, TicketAction.CANCEL));
        table.put(TicketStatus.DISPATCHED, EnumSet.of(TicketAction.START, TicketAction.CANCEL));
        table.put(TicketStatus.IN_REPAIR, EnumSet.of(TicketAction.COMPLETE));
        table.put(TicketStatus.COMPLETED, EnumSet.of(TicketAction.ACCEPT, TicketAction.REJECT));
        table.put(TicketStatus.ACCEPTED, EnumSet.noneOf(TicketAction.class));
        table.put(TicketStatus.CANCELLED, EnumSet.noneOf(TicketAction.class));
        table.replaceAll((status, actions) -> Collections.unmodifiableSet(actions));
        ALLOWED = Collections.unmodifiableMap(table);
    }

    private TicketStateMachine() {
        // 纯工具类，禁止实例化
    }

    /**
     * 计算一次迁移的目标状态；表外流转直接拒绝。
     *
     * @throws IllegalStateTransitionException 当前状态不允许该动作
     */
    public static TicketStatus transit(TicketStatus currentStatus, TicketAction action) {
        if (currentStatus == null || action == null) {
            throw new IllegalArgumentException("currentStatus 与 action 均不能为 null");
        }
        if (!allowedActionsFrom(currentStatus).contains(action)) {
            throw IllegalStateTransitionException.of(currentStatus, action);
        }
        return action.targetStatus();
    }

    /** 某个状态下允许执行的动作；终态返回空集。 */
    public static Set<TicketAction> allowedActionsFrom(TicketStatus currentStatus) {
        if (currentStatus == null) {
            return Set.of();
        }
        return ALLOWED.get(currentStatus);
    }

    /** 某个动作允许从哪些状态发起 —— 用于错误详情 {@code details.allowedFrom}。 */
    public static Set<TicketStatus> allowedFromStatuses(TicketAction action) {
        if (action == null) {
            return Set.of();
        }
        EnumSet<TicketStatus> fromStatuses = EnumSet.noneOf(TicketStatus.class);
        ALLOWED.forEach((status, actions) -> {
            if (actions.contains(action)) {
                fromStatuses.add(status);
            }
        });
        return Collections.unmodifiableSet(fromStatuses);
    }
}
