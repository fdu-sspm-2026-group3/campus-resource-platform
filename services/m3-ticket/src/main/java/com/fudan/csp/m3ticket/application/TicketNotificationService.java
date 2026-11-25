package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.OutboxAction;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.TicketRow;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 把"业务事实"翻译成一条待外发的通知（REQ-X-010）。
 *
 * <p><b>只入队，不在请求路径里发 HTTP。</b>通知是旁路（R-33）：它失败不能让派单失败，
 * 它慢也不该拖慢派单。入队是本地写，与状态变更同一个事务 ——
 * 事务回滚则通知记录一起消失，不会出现"工单没派出去但通知发了"。</p>
 *
 * <p>代价是延迟：通知在下一轮 outbox 扫描（默认 30 秒）发出。契约对通知没有时延要求，
 * 而把"发通知"塞回请求路径会重新引入 R-14 禁止的"事务内调外部服务"。</p>
 *
 * <p><b>收件人与变量在这里算好并存进 outbox</b>，补偿时不再重新推导：
 * 补偿发生在几分钟后，那时处理人可能已被改派、工单可能已被取消，
 * 重算会把通知发给错的人。</p>
 */
@Service
public class TicketNotificationService {

    /** 故障类别的中文名；模板正文直接展示，不把枚举常量抛给用户。 */
    private static final Map<String, String> CATEGORY_LABELS = Map.of(
            "AIR_CONDITIONER", "空调",
            "LIGHTING", "照明",
            "PROJECTOR", "投影设备",
            "NETWORK", "网络",
            "PLUMBING", "水电",
            "FURNITURE", "家具",
            "CLEANING", "保洁",
            "OTHER", "其他");

    private final M3OutboxRepository outbox;
    private final Clock clock;

    public TicketNotificationService(M3OutboxRepository outbox, Clock clock) {
        this.outbox = outbox;
        this.clock = clock;
    }

    /**
     * 派单通知。
     *
     * <p><b>收件人是上报人，不是维修人员</b> —— 这一点按模板正文定，不按需求标题的措辞定：
     * {@code TICKET_DISPATCHED} 的正文是"您上报的故障……已派单给维修人员"，
     * 只有上报人读得通。把被派维修人员当成收件人会让这条消息自相矛盾。</p>
     *
     * <p>REQ-M3-002 要求的"被派维修人员收到通知"因此<b>仍缺模板码</b>
     * （d-notify 侧只登记了三个 M3 模板），已登记 docs/05 GAP-058。
     * 补模板要改 d-notify 的种子与契约，属跨模块改动，不能由 M3 单方面决定。</p>
     */
    @Transactional
    public void dispatched(TicketRow ticket) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("ticketNo", ticket.ticketNo());
        variables.put("location", location(ticket.roomId(), ticket.seatId()));
        variables.put("category", CATEGORY_LABELS.getOrDefault(ticket.category(), ticket.category()));
        enqueue(ticket.id(), OutboxAction.NOTIFY_DISPATCHED, ticket.reporterId(), variables);
    }

    @Transactional
    public void assigned(TicketRow ticket, long assigneeId, long transitionId) {
        outbox.enqueueEvent(ticket.id(), OutboxAction.NOTIFY_ASSIGNED, transitionId, assigneeId,
                Map.of("ticketNo", ticket.ticketNo(), "room", "教室 " + ticket.roomId(),
                        "category", CATEGORY_LABELS.getOrDefault(ticket.category(), ticket.category())), clock.instant());
    }

    @Transactional
    public void acceptance(TicketRow ticket, boolean accepted, String reason, long transitionId) {
        outbox.enqueueEvent(ticket.id(), OutboxAction.NOTIFY_ACCEPTANCE_RESULT, transitionId, ticket.reporterId(),
                Map.of("ticketNo", ticket.ticketNo(), "result", accepted ? "验收通过" : "退回维修",
                        "reason", reason == null || reason.isBlank() ? "无" : reason.strip()), clock.instant());
    }

    /**
     * 超时升级通知：发给配置的上级账号（REQ-M3-004）。
     *
     * <p>系统里没有组织层级，"上级"只能来自配置（{@code m3.escalation.supervisor-user-id}）。
     * 未配置时仍然留一条记录并直接置 {@code DEAD}：这是<b>配置缺失</b>，
     * 重试八次也不会变好，但必须出现在"待补偿"列表里让人看见，
     * 而不是发不出去就当作没发生。</p>
     *
     * @param level {@code 1}（派单后未接单）/ {@code 2}（维修中超时未完工）
     */
    @Transactional
    public void escalated(long ticketId, String ticketNo, String level, String reason,
            long supervisorUserId) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("ticketNo", ticketNo);
        variables.put("level", level);
        variables.put("reason", reason);
        OutboxAction action = "1".equals(level)
                ? OutboxAction.NOTIFY_DISPATCH_TIMEOUT
                : OutboxAction.NOTIFY_REPAIR_TIMEOUT;
        enqueue(ticketId, action, supervisorUserId, variables);
    }

    /**
     * 评价通知（REQ-M3-006）。
     *
     * <p>用 {@code TICKET_ACCEPTED} 模板而不是在验收通过时发：该模板正文含
     * "感谢您的评价（${rating} 星）"，只有评价之后才有值。
     * 验收通过 / 退回本身的通知缺模板码（契约只登记了三个 M3 模板），
     * 属跨模块缺口，已登记 docs/05 GAP-058。</p>
     */
    @Transactional
    public void rated(long ticketId, String ticketNo, int score, long reporterId) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("ticketNo", ticketNo);
        variables.put("rating", String.valueOf(score));
        enqueue(ticketId, OutboxAction.NOTIFY_ACCEPTED, reporterId, variables);
    }

    private void enqueue(long ticketId, OutboxAction action, long recipientId,
            Map<String, String> variables) {
        long id = outbox.enqueue(ticketId, action, recipientId > 0 ? recipientId : null,
                variables, null, clock.instant());
        if (recipientId > 0) {
            return;
        }
        // 收件人算不出来：入队是为了留痕，置 DEAD 是为了不再做无用的八次重试
        outbox.markDeadIfPending(id, "通知收件人为空（" + action.name() + "）："
                + "升级通知需要配置 m3.escalation.supervisor-user-id", clock.instant());
    }

    private static String location(long roomId, Long seatId) {
        return seatId == null ? "教室 " + roomId : "教室 " + roomId + " 座位 " + seatId;
    }
}
