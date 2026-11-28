package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 列表 / 详情 / 时间线（REQ-M3-009 / 010）。
 *
 * <p>三条断言主线：</p>
 * <ul>
 *   <li><b>可见范围由服务端收口</b>：普通用户看不到别人的工单，
 *       传 {@code assigneeId} 也不会越权</li>
 *   <li><b>联系方式脱敏</b>：响应里只有 {@code 138****0000}，原文不出库（R-07）</li>
 *   <li><b>时间线可还原</b>：首条 REPORT 的 {@code fromStatus} 为 null，
 *       后续按发生顺序排列（契约 {@code getTicketTimeline}）</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class TicketQueryHttpTest {

    static final TicketFixture HTTP = new TicketFixture();
    static final java.util.List<String> LABEL_READS=new java.util.concurrent.CopyOnWriteArrayList<>();
    static volatile int labelStatus=200;
    static {
        HTTP.server.createContext("/people/labels",e -> {
            LABEL_READS.add(e.getRequestURI().getRawQuery()+":"+e.getRequestHeaders().getFirst("Authorization")
                    +":"+e.getRequestHeaders().getFirst("X-Caller-Service"));
            try(e) {
                byte[] bytes=TicketFixture.JSON.writeValueAsBytes(java.util.Map.of("items",java.util.List.of(
                        java.util.Map.of("id",12,"displayName","报修同学"),
                        java.util.Map.of("id",3041,"displayName","维修师傅"))));
                e.getResponseHeaders().set("Content-Type","application/json");
                e.sendResponseHeaders(labelStatus,bytes.length);e.getResponseBody().write(bytes);
            }
        });
    }

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final long REPORTER = 12L;
    private static final long OTHER_REPORTER = 13L;
    private static final long ASSIGNEE = 3041L;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        HTTP.properties(registry);
        registry.add("m3.identity.service-token",()->"test-label-service");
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
        LABEL_READS.clear();labelStatus=200;
    }

    @Test void req_m3_010_reporterGetsOnlyCurrentRelatedNamesWithServiceProof() throws Exception {
        long id=seedTicket("DISPATCHED",REPORTER,ASSIGNEE);
        mvc.perform(get("/api/m3/v1/tickets/{id}/participants",id)
                .header("Authorization","Bearer "+HTTP.token(""+REPORTER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.namesAvailable").value(true))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[1].displayName").value("维修师傅"));
        assertThat(LABEL_READS).hasSize(1);
        assertThat(LABEL_READS.get(0)).contains("12","3041",":Bearer test-label-service:m3-ticket");
    }
    @Test void req_m3_010_unrelatedCallerCannotReadNamesOrTriggerLookup() throws Exception {
        long id=seedTicket("DISPATCHED",REPORTER,ASSIGNEE);
        mvc.perform(get("/api/m3/v1/tickets/{id}/participants",id)
                .header("Authorization","Bearer "+HTTP.token(""+OTHER_REPORTER)))
                .andExpect(status().isForbidden());
        assertThat(LABEL_READS).isEmpty();
    }
    @Test void req_m3_010_nameFailureKeepsDetailAvailable() throws Exception {
        long id=seedTicket("DISPATCHED",REPORTER,ASSIGNEE);labelStatus=503;
        mvc.perform(get("/api/m3/v1/tickets/{id}/participants",id)
                .header("Authorization","Bearer "+HTTP.token(""+REPORTER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.namesAvailable").value(false))
                .andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/m3/v1/tickets/{id}",id).header("Authorization","Bearer "+HTTP.token(""+REPORTER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ticketId").value(id));
    }

    @Test
    void req_m3_010_ownAssignedAndReportedAreFilteredBeforePagination() throws Exception {
        long assigned=seedTicket("DISPATCHED", OTHER_REPORTER, REPORTER);
        long reported=seedTicket("DISPATCHED", REPORTER, ASSIGNEE);
        mvc.perform(get("/api/m3/v1/tickets").param("ownScope","assigned").param("size","1")
                        .header("Authorization","Bearer "+HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].ticketId").value(assigned));
        mvc.perform(get("/api/m3/v1/tickets").param("ownScope","reported")
                        .header("Authorization","Bearer "+HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].ticketId").value(reported));
        mvc.perform(get("/api/m3/v1/tickets").param("ownScope","others")
                        .header("Authorization","Bearer "+HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void req_m3_010_listOnlyShowsTicketsRelatedToViewer() throws Exception {
        long mine = seedTicket("REPORTED", REPORTER, null);
        long assigned = seedTicket("DISPATCHED", OTHER_REPORTER, ASSIGNEE);
        seedTicket("REPORTED", OTHER_REPORTER, null);

        mvc.perform(get("/api/m3/v1/tickets")
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].ticketId").value(mine));

        mvc.perform(get("/api/m3/v1/tickets")
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(ASSIGNEE))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].ticketId").value(assigned));
    }

    @Test
    void req_m3_010_listIgnoresAssigneeFilterForNonAdmin() throws Exception {
        seedTicket("DISPATCHED", OTHER_REPORTER, ASSIGNEE);

        mvc.perform(get("/api/m3/v1/tickets")
                        .param("assigneeId", String.valueOf(ASSIGNEE))
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk())
                // 非管理员传 assigneeId 不应看到别人的单
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void req_m3_010_listFiltersByStatusAndPaginates() throws Exception {
        long reported = seedTicket("REPORTED", REPORTER, null);
        seedTicket("DISPATCHED", REPORTER, ASSIGNEE);

        mvc.perform(get("/api/m3/v1/tickets")
                        .param("status", "REPORTED")
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].ticketId").value(reported));

        mvc.perform(get("/api/m3/v1/tickets")
                        .param("size", "1")
                        .param("page", "0")
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.size").value(1));
    }

    @Test
    void req_m3_010_detailMasksContactPhone() throws Exception {
        long id = seedTicket("REPORTED", REPORTER, null);

        mvc.perform(get("/api/m3/v1/tickets/{id}", id)
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contactPhoneMasked").value("138****0000"))
                .andExpect(jsonPath("$.contactPhone").doesNotExist())
                .andExpect(jsonPath("$.roomBlockActive").value(false))
                .andExpect(jsonPath("$.status").value("REPORTED"));
    }

    @Test
    void req_m3_010_detailIsForbiddenForUnrelatedUser() throws Exception {
        long id = seedTicket("REPORTED", REPORTER, null);

        mvc.perform(get("/api/m3/v1/tickets/{id}", id)
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(OTHER_REPORTER))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
    }

    @Test
    void req_m3_010_detailReturnsNotFoundForMissingTicket() throws Exception {
        mvc.perform(get("/api/m3/v1/tickets/{id}", 999999)
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void req_m3_009_timelineReturnsFullHistoryInOrder() throws Exception {
        long id = seedTicket("DISPATCHED", REPORTER, ASSIGNEE);
        appendTransition(id, null, "REPORTED", "REPORT", REPORTER, null, "2026-11-06T09:00:00+08:00");
        appendTransition(id, "REPORTED", "DISPATCHED", "DISPATCH", 3001L, "指派给 3 号楼维修组",
                "2026-11-06T09:25:00+08:00");

        mvc.perform(get("/api/m3/v1/tickets/{id}/timeline", id)
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketId").value(id))
                .andExpect(jsonPath("$.currentStatus").value("DISPATCHED"))
                .andExpect(jsonPath("$.records.length()").value(2))
                .andExpect(jsonPath("$.records[0].action").value("REPORT"))
                .andExpect(jsonPath("$.records[0].fromStatus").doesNotExist())
                .andExpect(jsonPath("$.records[1].action").value("DISPATCH"))
                .andExpect(jsonPath("$.records[1].fromStatus").value("REPORTED"))
                .andExpect(jsonPath("$.records[1].operatorId").value(3001))
                .andExpect(jsonPath("$.records[1].note").value("指派给 3 号楼维修组"));
    }

    @Test
    void req_m3_009_timelineIsForbiddenForUnrelatedUser() throws Exception {
        long id = seedTicket("REPORTED", REPORTER, null);

        mvc.perform(get("/api/m3/v1/tickets/{id}/timeline", id)
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(OTHER_REPORTER))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
    }

    // ---------------------------------------------------------------- 辅助方法

    private long seedTicket(String status, long reporterId, Long assigneeId) {
        String ticketNo = "T20261106" + String.format("%03d", 700 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        OffsetDateTime now = OffsetDateTime.parse("2026-11-06T10:00:00+08:00");
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, repair_note, dispatched_at)"
                        + " VALUES (?, ?, 7, 'LIGHTING', '3 号楼 302 投影仪无法开机', '13800000000', ?, ?, ?, ?)",
                ticketNo, status, reporterId, assigneeId,
                "COMPLETED".equals(status) ? "已更换投影仪灯泡，测试通过" : null,
                "DISPATCHED".equals(status) ? now : null);
        return jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = ?", Long.class, ticketNo);
    }

    private void appendTransition(long ticketId, String from, String to, String action, Long operatorId,
            String note, String occurredAt) {
        jdbc.update("INSERT INTO ticket_transitions (ticket_id, from_status, to_status, action, source,"
                        + " operator_id, note, occurred_at) VALUES (?, ?, ?, ?, 'USER', ?, ?, ?)",
                ticketId, from, to, action, operatorId, note, OffsetDateTime.parse(occurredAt));
    }
}
