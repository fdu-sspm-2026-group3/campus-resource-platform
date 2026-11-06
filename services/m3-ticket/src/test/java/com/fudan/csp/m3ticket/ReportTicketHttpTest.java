package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fudan.csp.m3ticket.domain.ticket.FaultCategory;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 故障上报（REQ-M3-001）的真实 HTTP 测试。
 *
 * <p>断言全部取自 {@code contracts/m3-ticket.v1.yaml}：请求体必填项与约束、
 * 201 响应字段、401/409 的错误码，以及"创建工单同时写一条 REPORT 流转日志"。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class ReportTicketHttpTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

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
    void req_m3_001_reportCreatesTicketAndSingleReportTransition() throws Exception {
        String body = json(validBody());

        String response = report(body, "report-basic", HTTP.token("12"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value(TicketStatus.REPORTED.name()))
                .andExpect(jsonPath("$.roomId").value(7))
                .andExpect(jsonPath("$.category").value(FaultCategory.LIGHTING.name()))
                .andExpect(jsonPath("$.alreadyProcessed").value(false))
                .andExpect(jsonPath("$.seatId").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(TicketFixture.JSON.readTree(response).get("ticketNo").asText())
                .as("工单编号形如 T + 8 位日期 + 3 位流水（契约 TicketCreatedResponse.ticketNo）")
                .matches("^T20261106\\d{3}$");

        Map<String, Object> ticket = jdbc.queryForMap(
                "SELECT ticket_no, status, room_id, seat_id, category, description, contact_phone,"
                        + " reporter_id, assignee_id, cardinality(images) AS image_count, room_block_active"
                        + " FROM tickets");
        assertThat(ticket.get("status")).isEqualTo(TicketStatus.REPORTED.name());
        assertThat(ticket.get("room_id")).isEqualTo(7L);
        assertThat(ticket.get("seat_id")).isNull();
        assertThat(ticket.get("category")).isEqualTo(FaultCategory.LIGHTING.name());
        assertThat(ticket.get("contact_phone")).isEqualTo("13800000000");
        assertThat(ticket.get("reporter_id")).isEqualTo(12L);
        assertThat(ticket.get("assignee_id")).isNull();
        assertThat(ticket.get("image_count")).isEqualTo(1);
        // 上报阶段不接触 M1，阻断标记保持 false（REQ-X-001 属后续块）
        assertThat(ticket.get("room_block_active")).isEqualTo(false);

        List<Map<String, Object>> transitions = jdbc.queryForList(
                "SELECT ticket_id, from_status, to_status, action, source, operator_id FROM ticket_transitions");
        assertThat(transitions).hasSize(1);
        Map<String, Object> transition = transitions.get(0);
        assertThat(transition.get("ticket_id")).isEqualTo(jdbc.queryForObject("SELECT id FROM tickets", Long.class));
        assertThat(transition.get("from_status")).isNull();
        assertThat(transition.get("to_status")).isEqualTo(TicketStatus.REPORTED.name());
        assertThat(transition.get("action")).isEqualTo("REPORT");
        assertThat(transition.get("source")).isEqualTo("USER");
        assertThat(transition.get("operator_id")).isEqualTo(12L);
    }

    @Test
    void req_m3_001_acceptsOptionalSeatAndOmitsImages() throws Exception {
        Map<String, Object> body = validBody();
        body.put("seatId", 10231);
        body.remove("images");

        report(json(body), "report-with-seat", HTTP.token("12"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.seatId").value(10231));

        assertThat(jdbc.queryForObject("SELECT seat_id FROM tickets", Long.class)).isEqualTo(10231L);
        assertThat(jdbc.queryForObject("SELECT cardinality(images) FROM tickets", Integer.class)).isZero();
    }

    // ---------------------------------------------------------------- 幂等（R-12）

    @Test
    void req_m3_001_replaysSameKeyWithSameBodyWithoutSecondSideEffect() throws Exception {
        String body = json(validBody());
        String token = HTTP.token("12");

        String first = report(body, "report-replay", token).andExpect(status().isCreated())
                .andExpect(jsonPath("$.alreadyProcessed").value(false))
                .andReturn().getResponse().getContentAsString();
        String replay = report(body, "report-replay", token).andExpect(status().isCreated())
                .andExpect(jsonPath("$.alreadyProcessed").value(true))
                .andReturn().getResponse().getContentAsString();

        var expected = TicketFixture.JSON.readTree(first);
        ((com.fasterxml.jackson.databind.node.ObjectNode) expected).put("alreadyProcessed", true);
        assertThat(TicketFixture.JSON.readTree(replay)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions", Integer.class)).isOne();
    }

    @Test
    void req_m3_001_rejectsSameKeyWithDifferentBody() throws Exception {
        String token = HTTP.token("12");
        report(json(validBody()), "report-conflict", token).andExpect(status().isCreated());

        Map<String, Object> other = validBody();
        other.put("description", "同一把钥匙换了一个完全不同的故障描述");
        report(json(other), "report-conflict", token)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isOne();
    }

    @Test
    void req_m3_001_assignsSequentialNumbersWithinSameDay() throws Exception {
        String token = HTTP.token("12");
        String first = report(json(validBody()), "report-seq-1", token)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String second = report(json(validBody()), "report-seq-2", token)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        String firstNo = TicketFixture.JSON.readTree(first).get("ticketNo").asText();
        String secondNo = TicketFixture.JSON.readTree(second).get("ticketNo").asText();
        assertThat(firstNo).matches("^T20261106\\d{3}$");
        assertThat(secondNo).matches("^T20261106\\d{3}$");
        assertThat(Long.parseLong(secondNo.substring(9))).isEqualTo(Long.parseLong(firstNo.substring(9)) + 1);
    }

    // ---------------------------------------------------------------- 认证与请求头

    @Test
    void req_m3_001_requiresAuthentication() throws Exception {
        mvc.perform(post("/api/m3/v1/tickets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(validBody()))
                        .header("Idempotency-Key", "report-anonymous"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isZero();
    }

    @Test
    void req_m3_001_rejectsExpiredToken() throws Exception {
        report(json(validBody()), "report-expired", HTTP.token("12", -600))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void req_m3_001_requiresIdempotencyKey() throws Exception {
        mvc.perform(post("/api/m3/v1/tickets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(validBody()))
                        .header("Authorization", "Bearer " + HTTP.token("12")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isZero();
    }

    // ---------------------------------------------------------------- 入参校验

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("invalidBodies")
    void req_m3_001_rejectsInvalidPayload(String scenario, Map<String, Object> body) throws Exception {
        report(json(body), "report-invalid-" + scenario.hashCode(), HTTP.token("12"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions", Integer.class)).isZero();
    }

    static Stream<Arguments> invalidBodies() {
        return Stream.of(
                Arguments.of("缺少 roomId", mutate(body -> body.remove("roomId"))),
                Arguments.of("roomId 小于 1", mutate(body -> body.put("roomId", 0))),
                Arguments.of("缺少 category", mutate(body -> body.remove("category"))),
                Arguments.of("category 不在枚举内", mutate(body -> body.put("category", "ELEVATOR"))),
                Arguments.of("缺少 description", mutate(body -> body.remove("description"))),
                Arguments.of("description 少于 5 字", mutate(body -> body.put("description", "灯坏"))),
                Arguments.of("description 超过 2000 字", mutate(body -> body.put("description", "灯".repeat(2001)))),
                Arguments.of("缺少 contactPhone", mutate(body -> body.remove("contactPhone"))),
                Arguments.of("contactPhone 不是手机号", mutate(body -> body.put("contactPhone", "12345678901"))),
                // 契约 additionalProperties: false —— 未知字段必须拒绝，不能静默丢弃
                Arguments.of("含未定义字段", mutate(body -> body.put("priority", "HIGH"))),
                Arguments.of("images 超过 3 张", mutate(body -> body.put("images", List.of(
                        "https://files.example.edu.cn/tickets/1.jpg",
                        "https://files.example.edu.cn/tickets/2.jpg",
                        "https://files.example.edu.cn/tickets/3.jpg",
                        "https://files.example.edu.cn/tickets/4.jpg")))));
    }

    // ---------------------------------------------------------------- 辅助

    private ResultActions report(String body, String idempotencyKey, String token) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/m3/v1/tickets")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .header("Idempotency-Key", idempotencyKey)
                .header("Authorization", "Bearer " + token);
        return mvc.perform(request);
    }

    /** 契约 ReportTicketRequest 的合法最小请求体。 */
    static Map<String, Object> validBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", 7);
        body.put("category", FaultCategory.LIGHTING.name());
        body.put("description", "座位上方灯管持续闪烁，影响晚自习");
        body.put("contactPhone", "13800000000");
        body.put("images", List.of("https://files.example.edu.cn/tickets/1.jpg"));
        return body;
    }

    /**
     * 把请求体序列化成 JSON 文本。
     *
     * <p>必须走 Jackson，不能直接 {@code Map.toString()} —— 后者产出
     * {@code {roomId=7, ...}} 这种非 JSON 文本，接口会一律回 400，
     * 于是"非法载荷应当被拒"的用例全部变成假绿（它们本来就期待 400）。</p>
     */
    static String json(Map<String, Object> body) {
        try {
            return TicketFixture.JSON.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("无法序列化测试请求体", e);
        }
    }

    private static Map<String, Object> mutate(java.util.function.Consumer<Map<String, Object>> change) {
        Map<String, Object> body = validBody();
        change.accept(body);
        return body;
    }
}
