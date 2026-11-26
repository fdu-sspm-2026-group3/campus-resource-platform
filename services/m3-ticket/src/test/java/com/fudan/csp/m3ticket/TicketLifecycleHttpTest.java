package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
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
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 开工 / 完工 / 验收 / 退回 / 取消的真实 HTTP 测试（REQ-M3-003 / 005 / 007）。
 *
 * <p>这一组的重点不是"状态变了没有"，而是契约里三条容易被写错的规则：</p>
 * <ol>
 *   <li><b>谁可以做</b>：开工与完工只有被派维修人员，验收 / 退回 / 取消只有上报人</li>
 *   <li><b>什么时候碰 M1</b>：开工下架、验收恢复；完工与退回不碰；
 *       取消要看本地是否真有生效中的阻断，不能靠状态推断</li>
 *   <li><b>M1 失败怎么办</b>：本地状态保留、落 outbox、返回 202 而不是 500</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import({TicketFixture.FixedTime.class, RoomBlockStub.Config.class})
class TicketLifecycleHttpTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final long REPORTER = 12L;
    private static final long ASSIGNEE = 3041L;
    private static final long OTHER = 3050L;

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

    @BeforeEach
    void prepare() {
        TicketFixture.clear(jdbc);
        jdbc.update("DELETE FROM m3_outbox");
        RoomBlockStub.reset();
    }

    // ------------------------------------------------------------------ 开工

    @Test
    void req_m3_003_startBlocksRoomAndReportsDownstream() throws Exception {
        long id = seedTicket("DISPATCHED", REPORTER, ASSIGNEE, false);

        transition(id, "start", "start-key-1", HTTP.token(String.valueOf(ASSIGNEE)), Map.of("note", "已到现场"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_REPAIR"))
                .andExpect(jsonPath("$.downstream.action").value("BLOCK_ROOM"))
                .andExpect(jsonPath("$.downstream.applied").value(true))
                .andExpect(jsonPath("$.downstream.affectedSeatCount").value(48))
                .andExpect(jsonPath("$.downstream.idempotencyKey")
                        .value("M3_MAINTENANCE:" + id + ":block"))
                .andExpect(jsonPath("$.alreadyProcessed").value(false));

        Map<String, Object> ticket = jdbc.queryForMap(
                "SELECT status, started_at, room_block_active FROM tickets WHERE id = ?", id);
        assertThat(ticket.get("status")).isEqualTo("IN_REPAIR");
        assertThat(ticket.get("started_at")).isNotNull();
        assertThat(ticket.get("room_block_active")).as("下架成功后本地必须记得阻断生效").isEqualTo(true);

        List<Map<String, Object>> logs = logs(id);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).get("action")).isEqualTo("START");
        assertThat(logs.get(0).get("from_status")).isEqualTo("DISPATCHED");
        assertThat(logs.get(0).get("note")).isEqualTo("已到现场");
    }

    @Test
    void req_m3_003_startIsRejectedForNonAssignee() throws Exception {
        long id = seedTicket("DISPATCHED", REPORTER, ASSIGNEE, false);

        transition(id, "start", "start-key-2", HTTP.token(String.valueOf(OTHER)), Map.of())
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("NOT_ASSIGNEE"));

        assertThat(currentStatus(id)).isEqualTo("DISPATCHED");
        assertThat(logs(id)).isEmpty();
        assertThat(RoomBlockStub.CALLS).isEmpty();
    }

    @Test
    void req_m3_003_startFromWrongStateIsConflict() throws Exception {
        long id = seedTicket("COMPLETED", REPORTER, ASSIGNEE, true);

        transition(id, "start", "start-key-3", HTTP.token(String.valueOf(ASSIGNEE)), Map.of())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE_TRANSITION"))
                .andExpect(jsonPath("$.details.currentStatus").value("COMPLETED"));
    }

    @Test
    void req_m3_003_startReplayReturnsFirstResultWithoutSecondBlock() throws Exception {
        long id = seedTicket("DISPATCHED", REPORTER, ASSIGNEE, false);
        Map<String, Object> body = Map.of("note", "已到现场");

        var first = transition(id, "start", "start-key-4", HTTP.token(String.valueOf(ASSIGNEE)), body)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var replay = transition(id, "start", "start-key-4", HTTP.token(String.valueOf(ASSIGNEE)), body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyProcessed").value(true))
                .andExpect(jsonPath("$.downstream.action").value("BLOCK_ROOM"))
                .andExpect(jsonPath("$.downstream.applied").value(true))
                .andExpect(jsonPath("$.downstream.affectedSeatCount").value(48))
                .andReturn().getResponse().getContentAsString();
        var firstBody = (com.fasterxml.jackson.databind.node.ObjectNode) TicketFixture.JSON.readTree(first);
        var replayBody = (com.fasterxml.jackson.databind.node.ObjectNode) TicketFixture.JSON.readTree(replay);
        firstBody.remove("alreadyProcessed"); replayBody.remove("alreadyProcessed");
        assertThat(replayBody).isEqualTo(firstBody);

        assertThat(logs(id)).hasSize(1);
        assertThat(RoomBlockStub.CALLS).containsExactly("block:" + id);
    }

    @Test
    void req_m3_003_startKeepsLocalStateAndQueuesOutboxWhenM1Fails() throws Exception {
        long id = seedTicket("DISPATCHED", REPORTER, ASSIGNEE, false);
        RoomBlockStub.failing = true;

        transition(id, "start", "start-key-5", HTTP.token(String.valueOf(ASSIGNEE)), Map.of())
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("DOWNSTREAM_SYNC_PENDING"))
                .andExpect(jsonPath("$.details.pendingAction").value("BLOCK_ROOM"))
                .andExpect(jsonPath("$.details.status").value("IN_REPAIR"));

        // 本地已提交：状态是 IN_REPAIR，但阻断还没生效 —— 这正是 202 要表达的含义
        assertThat(currentStatus(id)).isEqualTo("IN_REPAIR");
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).as("写回失败时不能假装阻断已生效").isEqualTo(false);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, action, attempts FROM m3_outbox WHERE ticket_id = ?", id);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("action")).isEqualTo("BLOCK_ROOM");
        assertThat(row.get("attempts")).isEqualTo(0);
    }

    // ------------------------------------------------------------ 完工 / 退回

    @Test
    void req_m3_005_completeRequiresRepairNote() throws Exception {
        long id = seedTicket("IN_REPAIR", REPORTER, ASSIGNEE, true);

        transition(id, "complete", "complete-1", HTTP.token(String.valueOf(ASSIGNEE)), Map.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));

        transition(id, "complete", "complete-2", HTTP.token(String.valueOf(ASSIGNEE)),
                Map.of("repairNote", "好了"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        assertThat(currentStatus(id)).isEqualTo("IN_REPAIR");
    }

    @Test
    void req_m3_005_completeStoresNoteAndDoesNotTouchM1() throws Exception {
        long id = seedTicket("IN_REPAIR", REPORTER, ASSIGNEE, true);
        String note = "更换出风口电机并加注冷媒，试运行 30 分钟正常";

        transition(id, "complete", "complete-3", HTTP.token(String.valueOf(ASSIGNEE)),
                Map.of("repairNote", note))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.downstream").doesNotExist());

        Map<String, Object> ticket = jdbc.queryForMap(
                "SELECT status, repair_note, completed_at, room_block_active FROM tickets WHERE id = ?", id);
        assertThat(ticket.get("status")).isEqualTo("COMPLETED");
        assertThat(ticket.get("repair_note")).isEqualTo(note);
        assertThat(ticket.get("completed_at")).isNotNull();
        assertThat(ticket.get("room_block_active")).as("完工不恢复座位，恢复发生在验收").isEqualTo(true);
        assertThat(RoomBlockStub.CALLS).isEmpty();
    }

    @Test
    void req_m3_005_rejectReturnsToRepairWithoutDownstream() throws Exception {
        long id = seedTicket("COMPLETED", REPORTER, ASSIGNEE, true);

        transition(id, "reject", "reject-1", HTTP.token(String.valueOf(REPORTER)),
                Map.of("reason", "出风口仍然有异响，未彻底修复"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_REPAIR"))
                .andExpect(jsonPath("$.downstream").doesNotExist());

        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).as("退回不释放阻断：座位仍在维修中").isEqualTo(true);
        assertThat(RoomBlockStub.CALLS).isEmpty();
        assertThat(logs(id).get(0).get("action")).isEqualTo("REJECT");
    }

    @Test
    void req_m3_005_acceptReleasesOnlyOwnBlock() throws Exception {
        long id = seedTicket("COMPLETED", REPORTER, ASSIGNEE, true);
        RoomBlockStub.stillBlockedSeats = List.of(10233L, 10241L);

        transition(id, "accept", "accept-1", HTTP.token(String.valueOf(REPORTER)), Map.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.downstream.action").value("RELEASE_ROOM"))
                .andExpect(jsonPath("$.downstream.stillBlockedSeats[0]").value(10233));

        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).isEqualTo(false);
        assertThat(RoomBlockStub.CALLS).containsExactly("release:" + id);
    }

    @Test
    void req_m3_005_acceptIsRejectedForNonReporter() throws Exception {
        long id = seedTicket("COMPLETED", REPORTER, ASSIGNEE, true);

        transition(id, "accept", "accept-2", HTTP.token(String.valueOf(ASSIGNEE)), Map.of())
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));

        assertThat(currentStatus(id)).isEqualTo("COMPLETED");
        assertThat(RoomBlockStub.CALLS).isEmpty();
    }

    // ------------------------------------------------------------------ 取消

    @Test
    void req_m3_007_cancelWithoutActiveBlockSkipsM1() throws Exception {
        long id = seedTicket("REPORTED", REPORTER, null, false);

        transition(id, "cancel", "cancel-1", HTTP.token(String.valueOf(REPORTER)),
                Map.of("reason", "点错了，重新报修"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.downstream").doesNotExist());

        assertThat(RoomBlockStub.CALLS).as("没有生效中的阻断就不该调 M1").isEmpty();
        assertThat(jdbc.queryForObject("SELECT cancelled_at FROM tickets WHERE id = ?",
                java.time.OffsetDateTime.class, id)).as("取消时间必须落库（ck_tickets_cancelled_at）").isNotNull();
    }

    @Test
    void req_m3_007_cancelWithActiveBlockReleasesIt() throws Exception {
        long id = seedTicket("DISPATCHED", REPORTER, ASSIGNEE, true);

        transition(id, "cancel", "cancel-2", HTTP.token(String.valueOf(REPORTER)), Map.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.downstream.action").value("RELEASE_ROOM"));

        assertThat(RoomBlockStub.CALLS).containsExactly("release:" + id);
        assertThat(jdbc.queryForObject("SELECT room_block_active FROM tickets WHERE id = ?",
                Boolean.class, id)).isEqualTo(false);
    }

    @Test
    void req_m3_007_cancelAfterAcceptIsConflict() throws Exception {
        long id = seedTicket("ACCEPTED", REPORTER, ASSIGNEE, false);

        transition(id, "cancel", "cancel-3", HTTP.token(String.valueOf(REPORTER)), Map.of())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE_TRANSITION"));

        assertThat(currentStatus(id)).isEqualTo("ACCEPTED");
    }

    // ---------------------------------------------------------------- 辅助方法

    private ResultActions transition(long ticketId, String action, String key, String token,
            Object body) throws Exception {
        return mvc.perform(post("/api/m3/v1/tickets/{id}:" + action, ticketId)
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json(body)));
    }

    private String currentStatus(long ticketId) {
        return jdbc.queryForObject("SELECT status FROM tickets WHERE id = ?", String.class, ticketId);
    }

    private List<Map<String, Object>> logs(long ticketId) {
        return jdbc.queryForList("SELECT from_status, to_status, action, source, operator_id, note"
                + " FROM ticket_transitions WHERE ticket_id = ? ORDER BY id", ticketId);
    }

    /**
     * 直接落一张指定状态的工单。
     *
     * <p>用 SQL 而不是走完整链路：本类要覆盖的是"从各状态发起某动作会怎样"，
     * 走链路会把前序动作的实现也绑进断言，失败时定位不到是本块的问题还是前一块的。</p>
     */
    private long seedTicket(String status, long reporterId, Long assigneeId, boolean blockActive) {
        String ticketNo = "T20261106" + String.format("%03d", 800 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        boolean needsNote = List.of("COMPLETED", "ACCEPTED").contains(status);
        java.time.OffsetDateTime now = java.time.OffsetDateTime.parse("2026-11-06T10:00:00+08:00");
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, repair_note, room_block_active,"
                        + " dispatched_at, started_at, completed_at, accepted_at, cancelled_at)"
                        + " VALUES (?, ?, 7, 'LIGHTING', '3 号楼 302 投影仪无法开机', '13800000000', ?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?)",
                ticketNo, status, reporterId, assigneeId,
                needsNote ? "已更换投影仪灯泡，测试通过" : null, blockActive,
                List.of("DISPATCHED", "IN_REPAIR", "COMPLETED", "ACCEPTED").contains(status) ? now : null,
                List.of("IN_REPAIR", "COMPLETED", "ACCEPTED").contains(status) ? now : null,
                List.of("COMPLETED", "ACCEPTED").contains(status) ? now : null,
                "ACCEPTED".equals(status) ? now : null,
                "CANCELLED".equals(status) ? now : null);
        return jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = ?", Long.class, ticketNo);
    }

    private static String json(Object value) {
        try {
            return TicketFixture.JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化测试请求体", e);
        }
    }
}
