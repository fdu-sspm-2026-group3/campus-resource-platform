package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.OutboxAction;
import com.fudan.csp.m3ticket.infrastructure.EscalationRepository;
import com.fudan.csp.m3ticket.infrastructure.EscalationRepository.OverdueRow;
import com.fudan.csp.m3ticket.infrastructure.EscalationConfigClient;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 超时升级（REQ-M3-004 / G3-25）。
 *
 * <p>两条独立的计时线，起点不同、阈值不同：</p>
 * <ol>
 *   <li>{@code DISPATCHED} 后超过 {@code dispatch-timeout} 未接单 → 升级（{@code level=1}）</li>
 *   <li>{@code IN_REPAIR} 后超过 {@code repair-timeout} 未完工 → 再升级（{@code level=2}）</li>
 * </ol>
 *
 * <p><b>"恰好一次"靠三处叠加，不靠调用方记得别重复调：</b></p>
 * <ul>
 *   <li>认领即置位：{@code *_escalated_at} 在同一条 {@code UPDATE ... RETURNING} 里写，
 *       并发扫描只有一个拿到该行</li>
 *   <li>日志唯一键：{@code M3_ESCALATE:{ticketId}:{stage}}，即使标记被人工清掉也不会写第二条</li>
 *   <li>通知幂等键：{@code M3_NOTIFY:{ticketId}:{kind}}，同时是 d-notify 的 bizKey</li>
 * </ul>
 *
 * <p><b>升级不改变工单状态。</b>它在时间线上是一条 {@code source=SYSTEM}、
 * {@code from_status = to_status} 的记录 —— 修不好的单子仍然是 {@code IN_REPAIR}，
 * 只是多了一个"该有人管了"的标记。因此 {@code V6} 放宽了
 * {@code ck_transitions_status_changed}，只给 {@code REASSIGN} 与 {@code ESCALATE} 开口子。</p>
 */
@Service
public class EscalationService {

    private static final Logger log = LoggerFactory.getLogger(EscalationService.class);

    /** 单轮每类最多处理多少条：升级不是紧急任务，积压分几轮处理比一次拉满更稳。 */
    private static final int BATCH_SIZE = 50;

    private static final String ACTION_ESCALATE = "ESCALATE";

    private final EscalationRepository repository;
    private final TicketNotificationService notifications;
    private final Clock clock;
    private final EscalationConfigClient configs;
    private final TransactionTemplate transactions;
    private final long supervisorUserId;
    private final TicketAuditService audit;

    public EscalationService(EscalationRepository repository, TicketNotificationService notifications,
            Clock clock, EscalationConfigClient configs, PlatformTransactionManager manager,
            @Value("${m3.escalation.supervisor-user-id:0}") long supervisorUserId, TicketAuditService audit) {
        this.repository = repository;
        this.notifications = notifications;
        this.clock = clock;
        this.configs = configs;
        this.transactions = new TransactionTemplate(manager);
        this.supervisorUserId = supervisorUserId;
        this.audit = audit;
    }

    /**
     * 生产环境的定时入口。
     *
     * <p>首次延迟 2 分钟：应用刚起时数据库连接池、JWKS 都还在预热，
     * 让升级扫描先等一轮，避免启动瞬间的噪声错误。</p>
     */
    @Scheduled(fixedDelayString = "${m3.escalation.poll-interval-ms:60000}",
            initialDelayString = "${m3.escalation.initial-delay-ms:120000}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void poll() {
        escalateDue(clock.instant());
    }

    /**
     * 执行一轮升级扫描。
     *
     * <p>整个批次一个事务：认领标记、流转日志、通知入队必须同生共死。
     * 若分成两段，第一段提交后进程崩溃，就会出现"标记说升级过了、时间线里没有、
     * 也没人收到通知"的静默丢失。</p>
     *
     * @param now 当前时刻，由调用方给出（测试可直接注入，不依赖真实时间流逝）
     * @return 本轮升级的工单数
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int escalateDue(Instant now) {
        // Resolve HTTP before acquiring any ticket lock; both stages share this immutable snapshot.
        var snapshot = configs.refresh();
        return transactions.execute(status -> escalateSnapshot(now, snapshot));
    }

    private int escalateSnapshot(Instant now, EscalationConfigClient.Snapshot snapshot) {
        int escalated = escalate(repository.claimDispatchOverdue(
                        now.minus(snapshot.dispatch().duration()), now, BATCH_SIZE),
                "1", OutboxAction.NOTIFY_DISPATCH_TIMEOUT, now);
        escalated += escalate(repository.claimRepairOverdue(
                        now.minus(snapshot.repair().duration()), now, BATCH_SIZE),
                "2", OutboxAction.NOTIFY_REPAIR_TIMEOUT, now);
        if (escalated > 0) {
            log.info("超时升级一轮：{} 张工单", escalated);
        }
        return escalated;
    }

    private int escalate(List<OverdueRow> rows, String level, OutboxAction action, Instant now) {
        int count = 0;
        for (OverdueRow row : rows) {
            String reason = "1".equals(level) ? "派单后超时未接单" : "维修超时未完工";
            String status = "1".equals(level) ? "DISPATCHED" : "IN_REPAIR";
            String note = reason + "（已升级至第 " + level + " 级）";

            boolean appended = repository.appendSystemTransition(row.ticketId(), status,
                    escalateKey(row.ticketId(), row.stage()), note, now);
            if (!appended) {
                // 日志已在（人工清过标记列或重复扫描）：不再重复通知
                log.debug("工单 {} 的 {} 阶段升级日志已存在，跳过", row.ticketNo(), row.stage());
                continue;
            }
            notifications.escalated(row.ticketId(), row.ticketNo(), level, reason, supervisorUserId);
            audit.transition(row.ticketId(), "ESCALATE", now);
            count++;
        }
        return count;
    }

    /**
     * 升级日志的幂等键。
     *
     * <p>与 outbox 的键区分开（{@code M3_ESCALATE:} 而不是 {@code M3_NOTIFY:}）：
     * 两者是不同表上的唯一约束，混用会让人以为"日志键就是通知键"，
     * 改一个忘改另一个时很难发现。</p>
     */
    private static String escalateKey(long ticketId, String stage) {
        return "M3_ESCALATE:" + ticketId + ":" + stage;
    }
}
