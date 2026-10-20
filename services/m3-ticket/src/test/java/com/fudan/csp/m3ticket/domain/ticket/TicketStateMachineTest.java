package com.fudan.csp.m3ticket.domain.ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 工单状态机的失败测试（G3-14，对应 REQ-M3-008）。
 *
 * <p><b>本块断言为 {@code A-RED}</b>：{@code TicketStateMachine} 等被测类尚未实现，
 * 本测试编译即失败（{@code cannot find symbol}），失败信息直接指向"实现尚未存在"。
 * 按 {@code docs/09} §8，禁止为了让断言通过而修改或禁用本测试，
 * 转绿只能靠 G3-15 的实现。</p>
 *
 * <p>期望行为来自 {@code contracts/m3-ticket.v1.yaml} 的 {@code info.description §1}
 * 状态机表与 {@code components.responses.Conflict} 的 {@code illegalTransition} 示例：</p>
 * <ul>
 *   <li>表内流转：返回目标状态；</li>
 *   <li>表外流转：抛 {@link IllegalStateTransitionException}，错误码
 *       {@code ILLEGAL_STATE_TRANSITION}（已在契约登记），{@code details} 含
 *       {@code currentStatus} / {@code attemptedAction} / {@code allowedFrom}；</li>
 *   <li>异常在<b>任何状态写入之前</b>抛出，因此调用方不会看到"状态已变但日志未写"的中间态；</li>
 *   <li>{@code ACCEPTED}、{@code CANCELLED} 为终态，不允许任何迁出。</li>
 * </ul>
 *
 * <p>约束：R-19（方法名含需求编号）、R-45（一次一块）、R-16/R-17（不得空断言、不得 mock 被测逻辑）。
 * 本测试为纯内存单元测试，不依赖数据库，因此不引入 Testcontainers。</p>
 */
class TicketStateMachineTest {

    /** 契约 §1 状态机表逐行映射——测试侧独立维护，不得从实现反推。 */
    private record LegalTransition(TicketStatus from, TicketAction action, TicketStatus to) {}

    private static final List<LegalTransition> LEGAL =
            List.of(
                    new LegalTransition(TicketStatus.REPORTED, TicketAction.DISPATCH, TicketStatus.DISPATCHED),
                    new LegalTransition(TicketStatus.REPORTED, TicketAction.CANCEL, TicketStatus.CANCELLED),
                    new LegalTransition(TicketStatus.DISPATCHED, TicketAction.START, TicketStatus.IN_REPAIR),
                    new LegalTransition(TicketStatus.DISPATCHED, TicketAction.CANCEL, TicketStatus.CANCELLED),
                    new LegalTransition(TicketStatus.IN_REPAIR, TicketAction.COMPLETE, TicketStatus.COMPLETED),
                    new LegalTransition(TicketStatus.COMPLETED, TicketAction.ACCEPT, TicketStatus.ACCEPTED),
                    new LegalTransition(TicketStatus.COMPLETED, TicketAction.REJECT, TicketStatus.IN_REPAIR));

    /** 动作 → 目标状态。用于断言异常里的 {@code targetStatus} 与提示文案。 */
    private static final Map<TicketAction, TicketStatus> ACTION_TARGET =
            Map.of(
                    TicketAction.DISPATCH, TicketStatus.DISPATCHED,
                    TicketAction.START, TicketStatus.IN_REPAIR,
                    TicketAction.COMPLETE, TicketStatus.COMPLETED,
                    TicketAction.ACCEPT, TicketStatus.ACCEPTED,
                    TicketAction.REJECT, TicketStatus.IN_REPAIR,
                    TicketAction.CANCEL, TicketStatus.CANCELLED);

    /** 契约 §1 中明确点名的非法流转，必须全部出现在参数化用例里。 */
    private static final List<String> CONTRACT_FORBIDDEN = List.of(
            "ACCEPTED->REJECT",
            "CANCELLED->DISPATCH",
            "REPORTED->START",
            "REPORTED->COMPLETE",
            "IN_REPAIR->DISPATCH",
            "COMPLETED->DISPATCH");

    private static Set<TicketStatus> allowedFromOf(TicketAction action) {
        EnumSet<TicketStatus> froms = EnumSet.noneOf(TicketStatus.class);
        LEGAL.stream().filter(t -> t.action() == action).forEach(t -> froms.add(t.from()));
        return froms;
    }

    private static Stream<Arguments> legalTransitions() {
        return LEGAL.stream()
                .map(t -> Arguments.of(t.from(), t.action(), t.to()));
    }

    private static Stream<Arguments> illegalTransitions() {
        return Stream.of(TicketStatus.values())
                .flatMap(from -> Stream.of(TicketAction.values()).map(action -> Map.entry(from, action)))
                .filter(pair -> LEGAL.stream()
                        .noneMatch(t -> t.from() == pair.getKey() && t.action() == pair.getValue()))
                .map(pair -> Arguments.of(pair.getKey(), pair.getValue()));
    }

    // ==========================================================================
    // 1. 合法流转：必须返回契约表中登记的目标状态
    // ==========================================================================

    @ParameterizedTest(name = "[{index}] {0} --{1}--> {2}")
    @MethodSource("legalTransitions")
    @DisplayName("REQ-M3-008 合法流转返回目标状态")
    void req_m3_008_legalTransitionReturnsTargetStatus(
            TicketStatus from, TicketAction action, TicketStatus expected) {
        assertThat(TicketStateMachine.transit(from, action))
                .as("%s 执行 %s 应迁移到 %s", from, action, expected)
                .isEqualTo(expected);
    }

    // ==========================================================================
    // 2. 非法流转：必须拒绝，且错误码已在契约登记
    // ==========================================================================

    @ParameterizedTest(name = "[{index}] {0} --{1}--> 拒绝")
    @MethodSource("illegalTransitions")
    @DisplayName("REQ-M3-008 表外流转一律拒绝并给出契约错误码")
    void req_m3_008_illegalTransitionIsRejectedWithRegisteredErrorCode(
            TicketStatus from, TicketAction action) {
        TicketStatus target = ACTION_TARGET.get(action);

        assertThatThrownBy(() -> TicketStateMachine.transit(from, action))
                .as("%s 不允许执行 %s", from, action)
                .isInstanceOf(IllegalStateTransitionException.class)
                .hasMessage("工单当前状态为 %s，不允许迁移到 %s".formatted(from, target))
                .satisfies(thrown -> {
                    IllegalStateTransitionException error = (IllegalStateTransitionException) thrown;
                    assertThat(error.getCode())
                            .as("错误码必须在契约 §4 登记，客户端按码分支")
                            .isEqualTo("ILLEGAL_STATE_TRANSITION");
                    assertThat(error.getCurrentStatus()).isEqualTo(from);
                    assertThat(error.getAction()).isEqualTo(action);
                    assertThat(error.getTargetStatus()).isEqualTo(target);
                    assertThat(error.getAllowedFrom())
                            .as("details.allowedFrom 应告诉调用方该动作允许从哪些状态发起")
                            .containsExactlyInAnyOrderElementsOf(allowedFromOf(action));
                });
    }

    // ==========================================================================
    // 3. 终态：不允许任何迁出（契约 §1 "—" 行）
    // ==========================================================================

    @ParameterizedTest(name = "[{index}] 终态 {0} 不可迁出")
    @EnumSource(value = TicketStatus.class, names = {"ACCEPTED", "CANCELLED"})
    @DisplayName("REQ-M3-008 终态没有任何可执行动作")
    void req_m3_008_terminalStatesHaveNoAllowedActions(TicketStatus terminal) {
        assertThat(TicketStateMachine.allowedActionsFrom(terminal))
                .as("%s 是终态，不应存在任何迁出动作", terminal)
                .isEmpty();

        for (TicketAction action : TicketAction.values()) {
            assertThatThrownBy(() -> TicketStateMachine.transit(terminal, action))
                    .as("终态 %s 执行 %s 必须被拒绝", terminal, action)
                    .isInstanceOf(IllegalStateTransitionException.class);
        }
    }

    // ==========================================================================
    // 4. 参数化覆盖度自检：36 个 (状态, 动作) 组合无一遗漏
    // ==========================================================================

    @Test
    @DisplayName("REQ-M3-008 参数化表覆盖全部状态×动作组合，且与契约逐行一致")
    void req_m3_008_parameterTableCoversAllStatusActionPairs() {
        int allPairs = TicketStatus.values().length * TicketAction.values().length;

        assertThat(LEGAL).as("契约 §1 的合法流转行数").hasSize(7);
        assertThat(LEGAL.size() + (int) illegalTransitions().count())
                .as("合法 + 非法必须恰好覆盖 %d 个组合，少一条就是漏测", allPairs)
                .isEqualTo(allPairs);
        assertThat(LEGAL.stream().map(t -> t.from()).distinct().toList())
                .as("四个非终态都必须作为迁出起点出现")
                .containsExactlyInAnyOrder(
                        TicketStatus.REPORTED,
                        TicketStatus.DISPATCHED,
                        TicketStatus.IN_REPAIR,
                        TicketStatus.COMPLETED);
        assertThat(LEGAL)
                .as("动作与目标状态必须是固定的一对一映射（CANCEL 也是唯一目标）")
                .allSatisfy(t -> assertThat(ACTION_TARGET.get(t.action())).isEqualTo(t.to()));
    }

    @Test
    @DisplayName("REQ-M3-008 契约点名的非法流转均在拒绝集合内")
    void req_m3_008_contractNamedIllegalTransitionsAreRejected() {
        List<String> rejected = illegalTransitions()
                .map(args -> args.get()[0] + "->" + args.get()[1])
                .toList();

        assertThat(rejected)
                .as("契约 §1「明确禁止的流转示例」必须逐条被拒绝，否则文档与实现已经脱节")
                .containsAll(CONTRACT_FORBIDDEN);
    }
}
