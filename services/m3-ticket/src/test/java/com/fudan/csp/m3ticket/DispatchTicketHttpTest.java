package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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
 * 派单 / 改派（REQ-M3-002）的真实 HTTP 测试。
 *
 * <p>每条断言都能在 {@code contracts/m3-ticket.v1.yaml} 里找到出处：
 * {@code /tickets/{id}:dispatch} 的请求体约束、200 响应字段、409 的两种语义
 * （表外流转 / 幂等键复用）、以及契约 §3 的"同键重放不产生第二条流转日志"。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class DispatchTicketHttpTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    /** 契约路径模板：{@code POST /tickets/{id}:dispatch}。 */
    private static final String DISPATCH_URL = "/api/m3/v1/tickets/{id}:dispatch";

    /** 固定时钟 2026-11-06T10:00+08:00 下的派单时刻（契约示例带 +08:00 偏移）。 */
    private static final String DISPATCHED_AT = "2026-11-06T10:00:00+08:00";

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
    }

    // ---------------------------------------------------------------- 成功路径

    @Test
    void req_m3_002_dispatchMovesReportedToDispatched() throws Exception {
        long ticketId = reportTicket();
        String ticketNo = jdbc.queryForObject("SELECT ticket_no FROM tickets WHERE id = ?", String.class, ticketId);

        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketId").value(ticketId))
                .andExpect(jsonPath("$.ticketNo").value(ticketNo))
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.occurredAt").value(DISPATCHED_AT))
                .andExpect(jsonPath("$.alreadyProcessed").value(false))
                .andExpect(jsonPath("$.downstream").doesNotExist());

        Map<String, Object> ticket = jdbc.queryForMap(
                "SELECT status, assignee_id, dispatched_at, room_block_active FROM tickets WHERE id = ?", ticketId);
        assertThat(ticket.get("status")).isEqualTo("DISPATCHED");
        assertThat(ticket.get("assignee_id")).isEqualTo(3041L);
        assertThat(ticket.get("dispatched_at")).isNotNull();
        // 派单不接触 M1：阻断属开工（REQ-M3-003 / REQ-X-001）
        assertThat(ticket.get("room_block_active")).isEqualTo(false);

        List<Map<String, Object>> transitions = dispatchLogs(ticketId);
        assertThat(transitions).hasSize(1);
        Map<String, Object> log = transitions.get(0);
        assertThat(log.get("from_status")).isEqualTo("REPORTED");
        assertThat(log.get("to_status")).isEqualTo("DISPATCHED");
        assertThat(log.get("action")).isEqualTo("DISPATCH");
        assertThat(log.get("source")).isEqualTo("USER");
        assertThat(log.get("operator_id")).isEqualTo(12L);
        assertThat(log.get("note")).isEqualTo("按区域匹配到 3 号楼维修组");
    }

    @Test
    void req_m3_002_reassignKeepsStatusAndRecordsReassignLog() throws Exception {
        long ticketId = reportTicket();
        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk());
        Instant firstDispatchedAt = instantOf(jdbc.queryForMap(
                "SELECT dispatched_at FROM tickets WHERE id = ?", ticketId).get("dispatched_at"));

        dispatch(ticketId, "reassign-1", HTTP.token("12"), reassignBody(3050L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.alreadyProcessed").value(false));

        Map<String, Object> ticket = jdbc.queryForMap(
                "SELECT status, assignee_id, dispatched_at FROM tickets WHERE id = ?", ticketId);
        assertThat(ticket.get("status")).as("改派不改变状态（契约 info.description §1）")
                .isEqualTo("DISPATCHED");
        assertThat(ticket.get("assignee_id")).isEqualTo(3050L);
        assertThat(instantOf(ticket.get("dispatched_at"))).as("改派不改写首次派单时间，审计看流转日志")
                .isEqualTo(firstDispatchedAt);

        List<Map<String, Object>> transitions = dispatchLogs(ticketId);
        assertThat(transitions).hasSize(2);
        Map<String, Object> reassign = transitions.get(1);
        assertThat(reassign.get("from_status")).isEqualTo("DISPATCHED");
        assertThat(reassign.get("to_status")).isEqualTo("DISPATCHED");
        assertThat(reassign.get("action")).isEqualTo("REASSIGN");
    }

    // -------------------------------------------------------------------- 幂等

    @Test
    void req_m3_002_replayReturnsFirstResultWithoutSecondTransition() throws Exception {
        long ticketId = reportTicket();
        String first = dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        String second = dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyProcessed").value(true))
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andReturn().getResponse().getContentAsString();

        assertThat(TicketFixture.JSON.readTree(second).get("occurredAt"))
                .as("重放返回首次结果，时间不能变")
                .isEqualTo(TicketFixture.JSON.readTree(first).get("occurredAt"));
        assertThat(dispatchLogs(ticketId)).as("同键重放不得新增流转日志（契约 §3）").hasSize(1);
    }

    @Test
    void req_m3_002_replayAfterReassignStillReturnsFirstResult() throws Exception {
        long ticketId = reportTicket();
        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk());
        dispatch(ticketId, "reassign-1", HTTP.token("12"), reassignBody(3050L))
                .andExpect(status().isOk());

        // 工单此刻已是"改派后"的 DISPATCHED，若先判状态再判幂等，这里会误报 409
        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyProcessed").value(true))
                .andExpect(jsonPath("$.status").value("DISPATCHED"));

        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?", Long.class, ticketId))
                .as("重放不得把改派结果回滚成首次派单的处理人")
                .isEqualTo(3050L);
        assertThat(dispatchLogs(ticketId)).hasSize(2);
    }

    @Test
    void req_m3_002_sameKeyDifferentBodyIsRejected() throws Exception {
        long ticketId = reportTicket();
        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk());

        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3099L))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"))
                .andExpect(jsonPath("$.details.idempotencyKey").value("dispatch-1"));

        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?", Long.class, ticketId))
                .isEqualTo(3041L);
    }

    // ---------------------------------------------------------------- 状态约束

    @Test
    void req_m3_002_dispatchTwiceIsRejected() throws Exception {
        long ticketId = reportTicket();
        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isOk());

        dispatch(ticketId, "dispatch-2", HTTP.token("12"), dispatchBody(3050L))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE_TRANSITION"))
                .andExpect(jsonPath("$.details.currentStatus").value("DISPATCHED"))
                .andExpect(jsonPath("$.details.attemptedAction").value("DISPATCH"))
                .andExpect(jsonPath("$.details.allowedFrom[0]").value("REPORTED"));

        assertThat(jdbc.queryForObject("SELECT assignee_id FROM tickets WHERE id = ?", Long.class, ticketId))
                .as("非法流转不得改动处理人")
                .isEqualTo(3041L);
        assertThat(dispatchLogs(ticketId)).as("非法流转不得写流转日志").hasSize(1);
    }

    @Test
    void req_m3_002_reassignOnReportedIsRejected() throws Exception {
        long ticketId = reportTicket();

        dispatch(ticketId, "reassign-1", HTTP.token("12"), reassignBody(3050L))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE_TRANSITION"))
                .andExpect(jsonPath("$.details.currentStatus").value("REPORTED"))
                .andExpect(jsonPath("$.details.attemptedAction").value("REASSIGN"))
                .andExpect(jsonPath("$.details.allowedFrom[0]").value("DISPATCHED"));

        Map<String, Object> ticket = jdbc.queryForMap(
                "SELECT status, assignee_id FROM tickets WHERE id = ?", ticketId);
        assertThat(ticket.get("status")).isEqualTo("REPORTED");
        assertThat(ticket.get("assignee_id")).isNull();
        assertThat(dispatchLogs(ticketId)).isEmpty();
    }

    @ParameterizedTest(name = "[{index}] {0} 状态派单应 409")
    @MethodSource("nonDispatchableStatuses")
    void req_m3_002_dispatchRejectedFromNonReportedStates(String status) throws Exception {
        long ticketId = seedTicket(status);

        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE_TRANSITION"))
                .andExpect(jsonPath("$.details.currentStatus").value(status))
                .andExpect(jsonPath("$.details.allowedFrom[0]").value("REPORTED"));

        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id = ?", String.class, ticketId))
                .as("拒绝后状态保持不变")
                .isEqualTo(status);
        assertThat(dispatchLogs(ticketId)).isEmpty();
    }

    static Stream<Arguments> nonDispatchableStatuses() {
        return Stream.of("IN_REPAIR", "COMPLETED", "ACCEPTED", "CANCELLED").map(Arguments::of);
    }

    @Test
    void req_m3_002_dispatchMissingTicketReturnsNotFound() throws Exception {
        dispatch(999_999L, "dispatch-1", HTTP.token("12"), dispatchBody(3041L))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    // ------------------------------------------------------------------ 输入校验

    @Test
    void req_m3_002_dispatchRequiresToken() throws Exception {
        long ticketId = reportTicket();
        mvc.perform(post(DISPATCH_URL, ticketId)
                        .header("Idempotency-Key", "dispatch-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dispatchBody(3041L))))
                .andExpect(status().isUnauthorized());

        assertThat(jdbc.queryForObject("SELECT status FROM tickets WHERE id = ?", String.class, ticketId))
                .isEqualTo("REPORTED");
    }

    @Test
    void req_m3_002_dispatchRequiresIdempotencyKey() throws Exception {
        long ticketId = reportTicket();
        mvc.perform(post(DISPATCH_URL, ticketId)
                        .header("Authorization", "Bearer " + HTTP.token("12"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dispatchBody(3041L))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.details.header").value("Idempotency-Key"));
    }

    @Test
    void req_m3_002_dispatchRejectsUnknownField() throws Exception {
        long ticketId = reportTicket();
        Map<String, Object> body = dispatchBody(3041L);
        body.put("assigneeName", "张师傅");

        dispatch(ticketId, "dispatch-1", HTTP.token("12"), body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    @Test
    void req_m3_002_dispatchRejectsNonPositiveAssignee() throws Exception {
        long ticketId = reportTicket();
        dispatch(ticketId, "dispatch-1", HTTP.token("12"), dispatchBody(0L))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.details.fieldErrors.assigneeId").exists());
    }

    @Test
    void req_m3_002_dispatchRejectsUnparsableTicketId() throws Exception {
        // 契约的路径参数是 int64；非数字不能落到 500，也不能被当成"工单不存在"
        mvc.perform(post("/api/m3/v1/tickets/abc:dispatch")
                        .header("Authorization", "Bearer " + HTTP.token("12"))
                        .header("Idempotency-Key", "dispatch-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(dispatchBody(3041L))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    @Test
    void req_m3_002_dispatchRejectsOverlongNote() throws Exception {
        long ticketId = reportTicket();
        Map<String, Object> body = dispatchBody(3041L);
        body.put("note", "备".repeat(501));

        dispatch(ticketId, "dispatch-1", HTTP.token("12"), body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.details.fieldErrors.note").exists());
    }

    // -------------------------------------------------------------------- 夹具

    /** 走真实上报接口建单，保证派单测试面对的是契约允许的初始状态。 */
    private long reportTicket() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", 7);
        body.put("category", "LIGHTING");
        body.put("description", "3 号楼 302 投影仪无法开机");
        body.put("contactPhone", "13800000000");
        String response = mvc.perform(post("/api/m3/v1/tickets")
                        .header("Authorization", "Bearer " + HTTP.token("12"))
                        .header("Idempotency-Key", "report-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return TicketFixture.JSON.readTree(response).get("ticketId").asLong();
    }

    /**
     * 直接落一张指定状态的工单。
     *
     * <p>派单之外的迁移（开工/完工/验收/取消）尚未实现，但"从非 REPORTED 状态
     * 派单必须 409"是本块的契约义务，因此用 SQL 造前置状态，而不是跳过该分支。</p>
     */
    private long seedTicket(String status) {
        String ticketNo = "T20261106" + String.format("%03d", 900 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        boolean needsAssignee = List.of("IN_REPAIR", "COMPLETED", "ACCEPTED").contains(status);
        boolean needsRepairNote = List.of("COMPLETED", "ACCEPTED").contains(status);
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, repair_note, dispatched_at,"
                        + " accepted_at, cancelled_at)"
                        + " VALUES (?, ?, 7, 'LIGHTING', '3 号楼 302 投影仪无法开机', '13800000000', 12,"
                        + " ?, ?, now(), ?, ?)",
                ticketNo, status,
                needsAssignee ? 3041L : null,
                needsRepairNote ? "已更换投影仪灯泡，测试通过" : null,
                "ACCEPTED".equals(status) ? OffsetDateTime.parse(DISPATCHED_AT) : null,
                "CANCELLED".equals(status) ? OffsetDateTime.parse(DISPATCHED_AT) : null);
        return jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = ?", Long.class, ticketNo);
    }

    private ResultActions dispatch(long ticketId, String key, String token, Object body) throws Exception {
        return mvc.perform(post(DISPATCH_URL, ticketId)
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json(body)));
    }

    private List<Map<String, Object>> dispatchLogs(long ticketId) {
        return jdbc.queryForList("SELECT from_status, to_status, action, source, operator_id, note"
                + " FROM ticket_transitions WHERE ticket_id = ? AND action <> 'REPORT' ORDER BY id", ticketId);
    }

    private static Map<String, Object> dispatchBody(long assigneeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("assigneeId", assigneeId);
        body.put("note", "按区域匹配到 3 号楼维修组");
        return body;
    }

    private static Map<String, Object> reassignBody(long assigneeId) {
        Map<String, Object> body = dispatchBody(assigneeId);
        body.put("reassign", true);
        return body;
    }

    private static String json(Object value) {
        try {
            return TicketFixture.JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化测试请求体", e);
        }
    }

    /**
     * JDBC 把 {@code timestamptz} 取成 {@link java.sql.Timestamp}，直接与
     * {@code Instant} 比会得到"值相同但类型不同"的失败，比较前先归一。
     */
    private static Instant instantOf(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        return (Instant) value;
    }
}
