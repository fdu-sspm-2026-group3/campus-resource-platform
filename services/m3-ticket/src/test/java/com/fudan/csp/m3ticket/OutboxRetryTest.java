package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fudan.csp.m3ticket.application.OutboxDispatchService;
import com.fudan.csp.m3ticket.application.TicketTransitionWriter;
import com.fudan.csp.m3ticket.domain.ticket.TicketAction;
import com.fudan.csp.m3ticket.domain.ticket.TransitionCommand;
import com.fudan.csp.m3ticket.infrastructure.M3OutboxRepository;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * outbox 补偿（REQ-X-007，docs/02 §9.3）。
 *
 * <p>要证明的不是"重试代码能跑"，而是三件契约要求的事：</p>
 * <ol>
 *   <li>失败不被丢弃：每次失败都留下 {@code PENDING} 行与错误原因</li>
 *   <li>补偿成功后本地标记跟上：{@code room_block_active} / 座位恢复必须与 M1 一致</li>
 *   <li>重试用尽转 {@code DEAD}：不允许无限重试，也不允许悄悄消失</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import({TicketFixture.FixedTime.class, RoomBlockStub.Config.class})
class OutboxRetryTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final long REPORTER = 12L;
    private static final long ASSIGNEE = 3041L;
    private static final Instant NOW = TicketFixture.NOW;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        HTTP.properties(registry);
    }

    @AfterAll
    static void stop() {
        HTTP.close();
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    OutboxDispatchService dispatcher;

    @Autowired
    TicketTransitionWriter writer;

    @Autowired
    M3OutboxRepository outbox;

    @BeforeEach
    void prepare() {
        TicketFixture.clear(jdbc);
        jdbc.update("DELETE FROM m3_outbox");
        RoomBlockStub.reset();
    }

    @Test
    void req_x_007_committedStartRetainsWritebackBeforeAnyHttp() {
        long id = seedTicket("DISPATCHED", false);
        writer.apply(new TransitionCommand(id, ASSIGNEE, TicketAction.START, null), "crash-start", "{}");
        assertThat(RoomBlockStub.CALLS).isEmpty();
        assertThat(jdbc.queryForList("SELECT action FROM m3_outbox WHERE ticket_id = ?", String.class, id))
                .containsExactly("BLOCK_ROOM");
        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(1))).isEqualTo(1);
        assertThat(RoomBlockStub.CALLS).containsExactly("block:" + id);
    }

    @Test
    void req_x_007_enqueueFailureRollsBackStateAndTransition() {
        long id = seedTicket("DISPATCHED", false);
        jdbc.execute("ALTER TABLE m3_outbox ADD CONSTRAINT test_no_block CHECK (action <> 'BLOCK_ROOM')");
        try {
            assertThat(catchThrowable(() -> writer.apply(
                    new TransitionCommand(id, ASSIGNEE, TicketAction.START, null), "failed-enqueue", "{}")))
                    .isNotNull();
            assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id = ?", String.class, id))
                    .isEqualTo("DISPATCHED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id = ?",
                    Integer.class, id)).isZero();
            assertThat(RoomBlockStub.CALLS).isEmpty();
        } finally {
            jdbc.execute("ALTER TABLE m3_outbox DROP CONSTRAINT test_no_block");
        }
    }

    @Test
    void req_x_002_acceptWhileBlockUnconfirmedQueuesReleaseInOrder() throws Exception {
        long id = seedTicket("DISPATCHED", false);
        RoomBlockStub.failing = true;
        start(id, "order-start").andExpect(status().isAccepted());
        writer.apply(new TransitionCommand(id, ASSIGNEE, TicketAction.COMPLETE, "维修完成且现场验证"),
                "order-complete", "{\"note\":\"维修完成且现场验证\"}");
        accept(id, "order-accept").andExpect(status().isAccepted());
        assertThat(jdbc.queryForList("SELECT action FROM m3_outbox WHERE ticket_id = ? AND action IN ('BLOCK_ROOM','RELEASE_ROOM') ORDER BY id",
                String.class, id)).containsExactly("BLOCK_ROOM", "RELEASE_ROOM");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=? AND action='NOTIFY_ACCEPTANCE_RESULT'",
                Integer.class, id)).isEqualTo(1);
        assertThat(RoomBlockStub.CALLS).containsExactly("block:" + id);
        RoomBlockStub.failing = false;
        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(30))).isEqualTo(1);
        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(31))).isEqualTo(1);
        assertThat(RoomBlockStub.CALLS).containsExactly("block:" + id, "block:" + id, "release:" + id);
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).isFalse();
        assertThat(jdbc.queryForList("SELECT status FROM m3_outbox WHERE ticket_id = ? AND action IN ('BLOCK_ROOM','RELEASE_ROOM')", String.class, id))
                .containsOnly("SENT").hasSize(2);
    }

    @Test
    void req_x_007_expiredClaimCannotOverwriteNewerConfirmation() throws Exception {
        long id = seedTicket("DISPATCHED", false);
        RoomBlockStub.failing = true;
        start(id, "stale-claim").andExpect(status().isAccepted());
        var old = outbox.claimDue(NOW.plusSeconds(30), 1).get(0);
        var newer = outbox.claimDue(NOW.plusSeconds(150), 1).get(0);
        assertThat(outbox.markSent(old, NOW.plusSeconds(151))).isFalse();
        outbox.markDead(old, "late fatal error", NOW.plusSeconds(151));
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE id=?", String.class, newer.id())).isEqualTo("PENDING");
        assertThat(outbox.markSent(newer, NOW.plusSeconds(151))).isTrue();
        outbox.markRetry(old.id(), old.attempts(), java.time.Duration.ofSeconds(15),
                "late failure", NOW.plusSeconds(152));
        assertThat(jdbc.queryForObject("SELECT last_error FROM m3_outbox WHERE id = ?",
                String.class, old.id())).isNull();
    }

    @Test
    void req_x_007_blockFailureIsCompensatedAfterRecovery() throws Exception {
        long id = seedTicket("DISPATCHED", false);
        RoomBlockStub.failing = true;
        start(id, "start-outbox-1").andExpect(status().isAccepted());

        RoomBlockStub.failing = false;
        int sent = dispatcher.dispatchDue(NOW.plusSeconds(30));

        assertThat(sent).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id = ?",
                String.class, id)).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).as("补偿成功后必须回填阻断标记").isEqualTo(true);
        assertThat(jdbc.queryForObject("SELECT sent_at FROM m3_outbox WHERE ticket_id = ?",
                OffsetDateTime.class, id)).isNotNull();
    }

    @Test
    void req_x_007_localWriteFailureKeepsSuccessfulRemoteCallRetryable() throws Exception {
        long id = seedTicket("DISPATCHED", false);
        RoomBlockStub.failing = true;
        start(id, "retry-local-write").andExpect(status().isAccepted());
        RoomBlockStub.failing = false;

        // Simulate a real PostgreSQL rejection after the remote call has succeeded.
        jdbc.execute("ALTER TABLE tickets ADD CONSTRAINT test_reject_block_flag CHECK (NOT room_block_active)");
        Instant dispatchAt = NOW.plusSeconds(1);
        try {
            Throwable dispatchFailure = catchThrowable(() -> assertThat(dispatcher.dispatchDue(dispatchAt)).isZero());
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT status, sent_at FROM m3_outbox WHERE ticket_id = ?", id);
            assertThat(row).containsEntry("status", "PENDING").containsEntry("sent_at", null);
            assertThat(RoomBlockStub.CALLS).containsExactly("block:" + id, "block:" + id);
            assertThat(dispatchFailure).isNull();
        } finally {
            jdbc.execute("ALTER TABLE tickets DROP CONSTRAINT test_reject_block_flag");
        }

        assertThat(dispatcher.dispatchDue(dispatchAt.plusSeconds(120))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id = ?",
                String.class, id)).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).isTrue();
        assertThat(RoomBlockStub.REQUESTS).containsOnly(RoomBlockStub.REQUESTS.get(0)).hasSize(3);
    }

    @Test
    void req_x_007_retryPreservesInitialBlockRequest() throws Exception {
        long id = seedTicket("DISPATCHED", false);
        RoomBlockStub.failing = true;
        start(id, "stable-block-request").andExpect(status().isAccepted());
        RoomBlockStub.Writeback first = RoomBlockStub.REQUESTS.get(0);
        assertThat(first.requestedBy()).isEqualTo(ASSIGNEE);

        RoomBlockStub.failing = false;
        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(1))).isEqualTo(1);
        assertThat(RoomBlockStub.REQUESTS).containsExactly(first, first);
    }

    @Test
    void req_x_007_releaseFailureIsCompensatedAfterRecovery() throws Exception {
        long id = seedTicket("COMPLETED", true);
        RoomBlockStub.failing = true;
        accept(id, "accept-outbox-1").andExpect(status().isAccepted());

        RoomBlockStub.failing = false;
        dispatcher.dispatchDue(NOW.plusSeconds(30));

        assertThat(jdbc.queryForObject("SELECT action FROM m3_outbox WHERE ticket_id = ? AND action='RELEASE_ROOM'",
                String.class, id)).isEqualTo("RELEASE_ROOM");
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).as("恢复补偿成功后座位不再算下架").isEqualTo(false);
    }

    @Test
    void req_x_007_retryPreservesInitialReleaseRequest() throws Exception {
        long id = seedTicket("COMPLETED", true);
        RoomBlockStub.failing = true;
        accept(id, "stable-release-request").andExpect(status().isAccepted());
        RoomBlockStub.Writeback first = RoomBlockStub.REQUESTS.get(0);

        RoomBlockStub.failing = false;
        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(1))).isEqualTo(1);
        assertThat(RoomBlockStub.REQUESTS).containsExactly(first, first);
    }

    @Test
    void req_x_007_repeatedFailuresTurnDeadAfterMaxAttempts() throws Exception {
        long id = seedTicket("DISPATCHED", false);
        RoomBlockStub.failing = true;
        start(id, "start-outbox-2").andExpect(status().isAccepted());

        Instant cursor = NOW;
        for (int attempt = 1; attempt <= 8; attempt++) {
            cursor = cursor.plusSeconds(1);
            dispatcher.dispatchDue(cursor);
            // 退避把下次时间推后，模拟时间前进到下一次可重试的时刻
            cursor = cursor.plusSeconds(5 * 60 * 60);
        }

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, attempts, last_error FROM m3_outbox WHERE ticket_id = ?", id);
        assertThat(row.get("status")).isEqualTo("DEAD");
        assertThat(row.get("attempts")).isEqualTo(8);
        assertThat(row.get("last_error")).as("DEAD 必须留下最后一次失败原因").isNotNull();
    }

    // ---------------------------------------------------------------- 辅助方法

    private org.springframework.test.web.servlet.ResultActions start(long ticketId, String key)
            throws Exception {
        return mvc.perform(post("/api/m3/v1/tickets/{id}:start", ticketId)
                .header("Authorization", "Bearer " + HTTP.token(String.valueOf(ASSIGNEE)))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"));
    }

    private org.springframework.test.web.servlet.ResultActions accept(long ticketId, String key)
            throws Exception {
        return mvc.perform(post("/api/m3/v1/tickets/{id}:accept", ticketId)
                .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER)))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"));
    }

    private long seedTicket(String status, boolean blockActive) {
        String ticketNo = "T20261106" + String.format("%03d", 500 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        OffsetDateTime now = OffsetDateTime.parse("2026-11-06T10:00:00+08:00");
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, repair_note, room_block_active,"
                        + " dispatched_at, started_at, completed_at)"
                        + " VALUES (?, ?, 7, 'LIGHTING', '3 号楼 302 投影仪无法开机', '13800000000', ?, 3041,"
                        + " ?, ?, ?, ?, ?)",
                ticketNo, status, REPORTER,
                "COMPLETED".equals(status) ? "已更换投影仪灯泡，测试通过" : null, blockActive,
                now, now, "COMPLETED".equals(status) ? now : null);
        return jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = ?", Long.class, ticketNo);
    }
}
