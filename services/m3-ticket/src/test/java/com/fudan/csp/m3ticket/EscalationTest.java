package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fudan.csp.m3ticket.application.EscalationService;
import com.fudan.csp.m3ticket.application.TicketNotificationService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 超时升级（REQ-M3-004 / G3-25）。
 *
 * <p>要证明的是四件事，都是验收标准里的原话：</p>
 * <ol>
 *   <li>两条计时线各自生效：派单后未接单、维修中未完工</li>
 *   <li>没到点的不升级 —— 否则阈值形同虚设，还会每天打扰上级</li>
 *   <li><b>恰好一次</b>：连扫两轮只产生一条升级日志、一条通知</li>
 *   <li>升级不改变工单状态（仍在原状态等处理），但时间线上看得见</li>
 * </ol>
 *
 * <p>阈值用默认值（30 分钟 / 4 小时），把"过期"构造在数据里而不是改配置：
 * 这样测试同时验证了默认值的量级是合理的。</p>
 */
@SpringBootTest
@Testcontainers
@Import({TicketFixture.FixedTime.class, RoomBlockStub.Config.class, NotifyStub.Config.class})
class EscalationTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final long REPORTER = 12L;
    private static final long ASSIGNEE = 3041L;
    private static final long SUPERVISOR = 9001L;
    private static final Instant NOW = TicketFixture.NOW;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        HTTP.properties(registry);
        // 系统里没有组织层级，"上级"只能来自配置项本身
        registry.add("m3.escalation.supervisor-user-id", () -> SUPERVISOR);
    }

    @AfterAll
    static void stop() {
        HTTP.close();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    EscalationService escalation;

    @Autowired
    org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor schedules;

    @Autowired
    TicketNotificationService notifications;

    @BeforeEach
    void prepare() {
        TicketFixture.clear(jdbc);
        NotifyStub.reset();
    }

    @Test
    void req_m3_004_dispatchStageEscalatesExactlyOnce() {
        long id = seed("DISPATCHED", NOW.minusSeconds(31 * 60), null);

        assertThat(escalation.escalateDue(NOW)).as("超过 30 分钟未接单应升级").isEqualTo(1);
        assertThat(escalation.escalateDue(NOW.plusSeconds(60))).as("同一阶段不得重复升级").isZero();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ticket_transitions WHERE ticket_id = ? AND action = 'ESCALATE'",
                Integer.class, id)).isEqualTo(1);

        Map<String, Object> log = jdbc.queryForMap(
                "SELECT source, operator_id, from_status, to_status, note FROM ticket_transitions"
                        + " WHERE ticket_id = ? AND action = 'ESCALATE'", id);
        assertThat(log.get("source")).as("升级由定时任务产生").isEqualTo("SYSTEM");
        assertThat(log.get("operator_id")).as("系统动作没有操作人").isNull();
        assertThat(log.get("from_status")).as("升级不改变工单状态").isEqualTo("DISPATCHED");
        assertThat(log.get("to_status")).isEqualTo("DISPATCHED");

        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id = ?", String.class, id))
                .as("升级不推进状态机").isEqualTo("DISPATCHED");
        assertThat(jdbc.queryForObject("SELECT dispatch_escalated_at FROM tickets WHERE id = ?",
                OffsetDateTime.class, id)).as("升级标记必须置位（恰好一次的依据）").isNotNull();

        Map<String, Object> outbox = jdbc.queryForMap(
                "SELECT action, status, recipient_id, payload->>'level' AS level"
                        + " FROM m3_outbox WHERE ticket_id = ?", id);
        assertThat(outbox.get("action")).isEqualTo("NOTIFY_DISPATCH_TIMEOUT");
        assertThat(outbox.get("status")).isEqualTo("PENDING");
        assertThat(outbox.get("recipient_id")).as("升级通知发给配置的上级").isEqualTo(SUPERVISOR);
        assertThat(outbox.get("level")).isEqualTo("1");
    }

    @Test
    void req_m3_004_repairStageEscalatesAtSecondLevel() {
        long id = seed("IN_REPAIR", null, NOW.minusSeconds(5 * 60 * 60));

        assertThat(escalation.escalateDue(NOW)).as("维修超过 4 小时未完工应升级").isEqualTo(1);

        Map<String, Object> outbox = jdbc.queryForMap(
                "SELECT action, payload->>'level' AS level, payload->>'reason' AS reason"
                        + " FROM m3_outbox WHERE ticket_id = ?", id);
        assertThat(outbox.get("action")).isEqualTo("NOTIFY_REPAIR_TIMEOUT");
        assertThat(outbox.get("level")).as("维修阶段是第二次升级").isEqualTo("2");
        assertThat(outbox.get("reason")).isEqualTo("维修超时未完工");
        assertThat(jdbc.queryForObject("SELECT repair_escalated_at FROM tickets WHERE id = ?",
                OffsetDateTime.class, id)).isNotNull();
    }

    @Test
    void req_m3_004_withinWindowIsNotEscalated() {
        long id = seed("DISPATCHED", NOW.minusSeconds(10 * 60), null);

        assertThat(escalation.escalateDue(NOW)).as("才过 10 分钟不该升级").isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ticket_transitions WHERE ticket_id = ?", Integer.class, id))
                .as("不该留下任何流转日志").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id = ?",
                Integer.class, id)).as("不该产生通知").isZero();
    }

    @Test
    void req_m3_004_missingSupervisorLeavesVisibleDeadRecord() {
        long id = seed("DISPATCHED", NOW.minusSeconds(31 * 60), null);

        // 直接以 0 调用：模拟 m3.escalation.supervisor-user-id 未配置
        notifications.escalated(id, "T20261106001", "1", "派单后超时未接单", 0L);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, last_error, recipient_id FROM m3_outbox WHERE ticket_id = ?", id);
        assertThat(row.get("status")).as("配置缺失不能靠重试自愈，直接 DEAD").isEqualTo("DEAD");
        assertThat((String) row.get("last_error")).contains("m3.escalation.supervisor-user-id");
        assertThat(row.get("recipient_id")).isNull();
    }

    @Test
    void req_m3_004_scheduledPollRollsBackWholeBatchAndRecoversExactlyOnce() {
        long dispatch = seed("DISPATCHED", NOW.minusSeconds(31 * 60), null);
        long repair = seed("IN_REPAIR", null, NOW.minusSeconds(5 * 60 * 60));
        jdbc.execute("ALTER TABLE m3_outbox ADD CONSTRAINT test_reject_escalation"
                + " CHECK (action <> 'NOTIFY_REPAIR_TIMEOUT')");
        try {
            Runnable scheduledPoll = schedules.getScheduledTasks().stream()
                    .map(task -> task.getTask().getRunnable())
                    .filter(task -> task instanceof org.springframework.scheduling.support.ScheduledMethodRunnable method
                            && method.getMethod().getDeclaringClass() == EscalationService.class
                            && method.getMethod().getName().equals("poll"))
                    .findFirst().orElseThrow();
            assertThatThrownBy(scheduledPoll::run).isInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            jdbc.execute("ALTER TABLE m3_outbox DROP CONSTRAINT test_reject_escalation");
        }
        assertThat(jdbc.queryForObject("SELECT dispatch_escalated_at FROM tickets WHERE id=?",
                OffsetDateTime.class, dispatch)).isNull();
        assertThat(jdbc.queryForObject("SELECT repair_escalated_at FROM tickets WHERE id=?",
                OffsetDateTime.class, repair)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE action='ESCALATE'",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox", Integer.class)).isZero();

        escalation.poll();
        escalation.poll();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE action='ESCALATE'",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE recipient_id=?",
                Integer.class, SUPERVISOR)).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT status FROM tickets ORDER BY id", String.class))
                .containsExactly("DISPATCHED", "IN_REPAIR");
    }

    @Test
    void req_m3_004_concurrentScheduledPollClaimsEachStageOnce() throws Exception {
        seed("DISPATCHED", NOW.minusSeconds(31 * 60), null);
        seed("IN_REPAIR", null, NOW.minusSeconds(5 * 60 * 60));
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { start.await(); escalation.poll(); return null; });
            var second = pool.submit(() -> { start.await(); escalation.poll(); return null; });
            start.countDown();
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            second.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE action='ESCALATE'",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox", Integer.class)).isEqualTo(2);
    }

    // ---------------------------------------------------------------- 辅助方法

    /**
     * 造一张"已经该升级"的工单。
     *
     * @param dispatchedAt 派单时间（判断"未接单超时"）
     * @param startedAt    开工时间（判断"未完工超时"）
     */
    private long seed(String status, Instant dispatchedAt, Instant startedAt) {
        String ticketNo = "T20261106" + String.format("%03d", 600 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, room_block_active,"
                        + " dispatched_at, started_at)"
                        + " VALUES (?, ?, 7, 'AIR_CONDITIONER', '3 号楼 302 空调不制冷', '13800000000',"
                        + "         ?, ?, false, ?, ?)",
                ticketNo, status, REPORTER, ASSIGNEE,
                dispatchedAt == null ? null : dispatchedAt.atOffset(java.time.ZoneOffset.UTC),
                startedAt == null ? null : startedAt.atOffset(java.time.ZoneOffset.UTC));
        return jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = ?", Long.class, ticketNo);
    }
}
