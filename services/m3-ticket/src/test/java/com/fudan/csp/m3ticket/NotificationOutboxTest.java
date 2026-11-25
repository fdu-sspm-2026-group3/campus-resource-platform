package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fudan.csp.m3ticket.application.OutboxDispatchService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
 * 通知外发（REQ-X-010 / G3-31）。
 *
 * <p>通知的验收点不是"发得出去"，而是四条更严格的：</p>
 * <ol>
 *   <li><b>先提交、后外发</b>：派单成功即便通知发不出去也不能失败（R-33）</li>
 *   <li><b>幂等</b>：同一条业务事实重试只发一条（bizKey = M3_NOTIFY:{id}:{kind}）</li>
 *   <li><b>不静默丢弃</b>：发不出去就留在 PENDING 并写清原因</li>
 *   <li><b>变量正确</b>：模板变量必须覆盖模板声明（REQ-D-014），否则 d-notify 直接拒绝</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import({TicketFixture.FixedTime.class, RoomBlockStub.Config.class, NotifyStub.Config.class})
class NotificationOutboxTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final long REPORTER = 12L;
    private static final long ASSIGNEE = 3041L;
    private static final long DISPATCHER = 3001L;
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

    @BeforeEach
    void prepare() {
        TicketFixture.clear(jdbc);
        RoomBlockStub.reset();
        NotifyStub.reset();
    }

    @Test
    void req_x_010_dispatchEnqueuesNotificationForReporter() throws Exception {
        long id = seed("REPORTED", false, false);

        dispatch(id, "dispatch-key-1", ASSIGNEE).andExpect(status().isOk());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT action, status, recipient_id, payload->>'ticketNo' AS ticket_no,"
                        + " payload->>'category' AS category FROM m3_outbox WHERE ticket_id = ? AND action='NOTIFY_DISPATCHED'", id);
        assertThat(row.get("action")).isEqualTo("NOTIFY_DISPATCHED");
        assertThat(row.get("status")).as("只入队，不在请求里发 HTTP").isEqualTo("PENDING");
        assertThat(row.get("recipient_id"))
                .as("模板正文是给上报人的（'您上报的故障……已派单'）").isEqualTo(REPORTER);
        assertThat(row.get("category")).as("枚举要翻成中文，不能把 AIR_CONDITIONER 抛给用户")
                .isEqualTo("空调");

        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(31))).isEqualTo(2);

        assertThat(NotifyStub.calls()).hasSize(2);
        assertThat(NotifyStub.calls().stream().filter(call -> call.startsWith("TICKET_DISPATCHED|")).toList()).hasSize(1);
        assertThat(NotifyStub.calls().stream().filter(call -> call.startsWith("TICKET_DISPATCHED|")).findFirst().orElseThrow())
                .startsWith("TICKET_DISPATCHED|M3_NOTIFY:" + id + ":dispatched|" + REPORTER + "|");
        assertThat(jdbc.queryForObject("SELECT status FROM m3_outbox WHERE ticket_id = ? AND action='NOTIFY_DISPATCHED'",
                String.class, id)).isEqualTo("SENT");
    }

    @Test
    void req_x_010_notifyFailureStaysPendingWithReason() throws Exception {
        long id = seed("REPORTED", false, false);
        NotifyStub.failing = true;

        dispatch(id, "dispatch-key-2", ASSIGNEE).andExpect(status().isOk());
        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(31))).isZero();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, attempts, last_error FROM m3_outbox WHERE ticket_id = ? AND action='NOTIFY_DISPATCHED'", id);
        assertThat(row.get("status")).as("通知失败不能丢，也不能让派单失败").isEqualTo("PENDING");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains("d-notify");
    }

    @Test
    void req_x_010_repeatedDispatchReplayDoesNotDuplicateNotification() throws Exception {
        long id = seed("REPORTED", false, false);

        dispatch(id, "dispatch-key-3", ASSIGNEE).andExpect(status().isOk());
        // 同键同体重放：不再写日志、不再入队
        dispatch(id, "dispatch-key-3", ASSIGNEE).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id = ?",
                Integer.class, id)).as("上报人和维修人员各一条，同事件重放不重复").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=? AND action='NOTIFY_DISPATCHED'",
                Integer.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=? AND action='NOTIFY_ASSIGNED'",
                Integer.class, id)).isEqualTo(1);
    }

    @Test void req_m3_002_reassignmentSnapshotsEachNewRecipientAndUsesCommittedEventKeys() throws Exception {
        long id = seed("REPORTED", false, false);
        dispatch(id, "assign-first", ASSIGNEE).andExpect(status().isOk());
        mvc.perform(post("/api/m3/v1/tickets/{id}:dispatch", id)
                .header("Authorization", "Bearer " + HTTP.token(String.valueOf(DISPATCHER)))
                .header("Idempotency-Key", "assign-second").contentType(MediaType.APPLICATION_JSON)
                .content("{\"assigneeId\":3050,\"reassign\":true}")).andExpect(status().isOk());
        var rows = jdbc.queryForList("SELECT recipient_id,idempotency_key,payload::text FROM m3_outbox"
                + " WHERE ticket_id=? AND action='NOTIFY_ASSIGNED' ORDER BY id", id);
        assertThat(rows).hasSize(2);
        assertThat(rows.stream().map(row -> row.get("recipient_id")).toList()).containsExactly(ASSIGNEE, 3050L);
        var events = jdbc.queryForList("SELECT id FROM ticket_transitions WHERE ticket_id=? ORDER BY id", Long.class, id);
        assertThat(rows.stream().map(row -> row.get("idempotency_key")).toList()).containsExactly(
                "M3_NOTIFY:" + id + ":assigned:" + events.get(0), "M3_NOTIFY:" + id + ":assigned:" + events.get(1));
        assertThat(rows.get(0).get("payload").toString()).contains("ticketNo", "room", "category");
        dispatcher.dispatchDue(NOW.plusSeconds(31));
        assertThat(NotifyStub.calls().stream().filter(call -> call.startsWith("TICKET_ASSIGNED|")).toList()).hasSize(2);
    }

    @Test void req_m3_005_rejectionAndRepeatedAcceptanceHaveSeparateExactlyOnceNotifications() throws Exception {
        long id = seed("COMPLETED", true, true);
        transition(id, "reject", REPORTER, "result-reject", "{\"reason\":\"照明仍然故障需要返修\"}");
        transition(id, "complete", ASSIGNEE, "result-complete", "{\"repairNote\":\"照明设施返修完成复验\"}");
        transition(id, "accept", REPORTER, "result-accept", "{}");
        transition(id, "accept", REPORTER, "result-accept", "{}");
        var rows = jdbc.queryForList("SELECT recipient_id,payload->>'result' AS result,payload->>'reason' AS reason,"
                + "idempotency_key FROM m3_outbox WHERE ticket_id=? AND action='NOTIFY_ACCEPTANCE_RESULT' ORDER BY id", id);
        assertThat(rows).hasSize(2);
        assertThat(rows.stream().map(row -> row.get("recipient_id")).toList()).containsExactly(REPORTER, REPORTER);
        assertThat(rows.stream().map(row -> row.get("result")).toList()).containsExactly("退回维修", "验收通过");
        assertThat(rows.stream().map(row -> row.get("reason")).toList()).containsExactly("照明仍然故障需要返修", "无");
        assertThat(rows.stream().map(row -> row.get("idempotency_key")).distinct().count()).isEqualTo(2);
        dispatcher.dispatchDue(NOW.plusSeconds(31));
        assertThat(NotifyStub.calls().stream().filter(call -> call.startsWith("TICKET_ACCEPTANCE_RESULT|")).toList()).hasSize(2);
    }

    @Test void req_m3_002_notificationInsertFailureRollsBackDispatchAndTransition() throws Exception {
        long id = seed("REPORTED", false, false);
        jdbc.execute("ALTER TABLE m3_outbox ADD CONSTRAINT reject_assigned_fixture CHECK(action<>'NOTIFY_ASSIGNED')");
        try {
            dispatch(id, "assigned-rollback", ASSIGNEE).andExpect(status().isInternalServerError());
            assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id=?", String.class, id)).isEqualTo("REPORTED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id=?", Integer.class, id)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=?", Integer.class, id)).isZero();
        } finally { jdbc.execute("ALTER TABLE m3_outbox DROP CONSTRAINT reject_assigned_fixture"); }
    }

    private void transition(long id, String action, long actor, String key, String body) throws Exception {
        mvc.perform(post("/api/m3/v1/tickets/{id}:" + action, id)
                .header("Authorization", "Bearer " + HTTP.token(String.valueOf(actor)))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    @Test
    void req_m3_006_ratingNotifiesWithScore() throws Exception {
        long id = seed("ACCEPTED", true, true);

        mvc.perform(post("/api/m3/v1/tickets/{id}/rating", id)
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER)))
                        .header("Idempotency-Key", "rating-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"score\":5,\"comment\":\"师傅很快\"}"))
                .andExpect(status().isCreated());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT action, recipient_id, payload->>'rating' AS rating"
                        + " FROM m3_outbox WHERE ticket_id = ?", id);
        assertThat(row.get("action")).isEqualTo("NOTIFY_ACCEPTED");
        assertThat(row.get("recipient_id")).isEqualTo(REPORTER);
        assertThat(row.get("rating")).as("模板正文含评分，所以只能在评价后发").isEqualTo("5");

        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(31))).isEqualTo(1);
        assertThat(NotifyStub.calls().get(0)).startsWith("TICKET_ACCEPTED|M3_NOTIFY:" + id + ":accepted|");
    }

    // ---------------------------------------------------------------- 辅助方法

    private org.springframework.test.web.servlet.ResultActions dispatch(long ticketId, String key,
            long assigneeId) throws Exception {
        return mvc.perform(post("/api/m3/v1/tickets/{id}:dispatch", ticketId)
                .header("Authorization", "Bearer " + HTTP.token(String.valueOf(DISPATCHER)))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"assigneeId\":" + assigneeId + "}"));
    }

    private long seed(String status, boolean withAssignee, boolean withNote) {
        String ticketNo = "T20261106" + String.format("%03d", 700 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        OffsetDateTime now = NOW.atOffset(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, repair_note, room_block_active,"
                        + " dispatched_at, started_at, completed_at, accepted_at)"
                        + " VALUES (?, ?, 7, 'AIR_CONDITIONER', '3 号楼 302 空调不制冷', '13800000000',"
                        + "         ?, ?, ?, false, ?, ?, ?, ?)",
                ticketNo, status, REPORTER,
                withAssignee ? ASSIGNEE : null,
                withNote ? "已加注制冷剂，测试通过" : null,
                "REPORTED".equals(status) ? null : now,
                withNote ? now : null,
                withNote ? now : null,
                withNote ? now : null);
        return jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = ?", Long.class, ticketNo);
    }
}
