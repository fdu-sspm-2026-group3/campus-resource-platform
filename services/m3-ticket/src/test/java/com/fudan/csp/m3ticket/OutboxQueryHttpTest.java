package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
 * 待补偿列表（REQ-X-007 / GAP-053，契约 {@code GET /outbox}）。
 *
 * <p>这个接口的"功能"很薄，真正要守的是三件事：</p>
 * <ol>
 *   <li><b>只有管理员能看</b>：{@code TICKET_MANAGE} 未登记前，除管理员外一律 403 —— fail-closed</li>
 *   <li><b>默认只列没发出去的</b>：{@code SENT} 是历史，混进来会让"待处理"数字虚高</li>
 *   <li><b>非法筛选值要报错</b>：静默忽略会让人以为"筛过了、没有卡住的记录"</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import({TicketFixture.FixedTime.class, RoomBlockStub.Config.class, NotifyStub.Config.class})
class OutboxQueryHttpTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final long REPORTER = 12L;
    private static final long ADMIN = 9002L;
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

    @BeforeEach
    void prepare() {
        TicketFixture.clear(jdbc);
    }

    @Test
    void req_x_007_outboxRequiresManagePermission() throws Exception {
        seedOutbox();

        mvc.perform(get("/api/m3/v1/outbox")
                        .header("Authorization", "Bearer " + HTTP.token(String.valueOf(REPORTER))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"))
                .andExpect(jsonPath("$.details.requiredPermission").value("TICKET_MANAGE"));
    }

    @Test
    void req_x_007_outboxListsDeadFirstAndHidesSentByDefault() throws Exception {
        seedOutbox();

        mvc.perform(get("/api/m3/v1/outbox")
                        .header("Authorization", "Bearer "
                                + HTTP.token(String.valueOf(ADMIN), List.of("TICKET_MANAGE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].status").value("DEAD"))
                .andExpect(jsonPath("$.items[0].lastError").isNotEmpty())
                .andExpect(jsonPath("$.items[1].status").value("PENDING"))
                .andExpect(jsonPath("$.items[1].recipientId").value(REPORTER));
    }

    @Test
    void req_x_007_outboxCanListSentExplicitly() throws Exception {
        seedOutbox();

        mvc.perform(get("/api/m3/v1/outbox")
                        .param("status", "SENT")
                        .header("Authorization", "Bearer "
                                + HTTP.token(String.valueOf(ADMIN), List.of("TICKET_MANAGE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].status").value("SENT"))
                .andExpect(jsonPath("$.items[0].sentAt").isNotEmpty());
    }

    @Test
    void req_x_007_outboxRejectsUnknownStatus() throws Exception {
        seedOutbox();

        mvc.perform(get("/api/m3/v1/outbox")
                        .param("status", "PENDNG")
                        .header("Authorization", "Bearer "
                                + HTTP.token(String.valueOf(ADMIN), List.of("TICKET_MANAGE"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    // ---------------------------------------------------------------- 辅助方法

    /** 造一张工单 + 三条补偿记录：DEAD 写回、PENDING 通知、SENT 恢复。 */
    private void seedOutbox() {
        OffsetDateTime now = NOW.atOffset(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, dispatched_at, started_at)"
                        + " VALUES ('T20261106990', 'IN_REPAIR', 7, 'LIGHTING', '3 号楼 302 灯不亮',"
                        + "         '13800000000', ?, 3041, ?, ?)",
                REPORTER, now, now);
        long ticketId = jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = 'T20261106990'",
                Long.class);

        insert(ticketId, "BLOCK_ROOM", "M3_MAINTENANCE:" + ticketId + ":block", "DEAD", 8,
                "M3 服务身份未配置（M3_SERVICE_TOKEN 为空，GAP-036）", null, null, now);
        insert(ticketId, "RELEASE_ROOM", "M3_MAINTENANCE:" + ticketId + ":release", "SENT", 1,
                null, null, now, now);
        insert(ticketId, "NOTIFY_DISPATCHED", "M3_NOTIFY:" + ticketId + ":dispatched", "PENDING", 1,
                "d-notify 暂不可用", REPORTER, null, now);
        assertThat(ticketId).isPositive();
    }

    private void insert(long ticketId, String action, String key, String status, int attempts,
            String lastError, Long recipientId, OffsetDateTime sentAt, OffsetDateTime at) {
        jdbc.update("INSERT INTO m3_outbox (ticket_id, action, idempotency_key, status, attempts,"
                        + " next_retry_at, last_error, recipient_id, payload, created_at, updated_at, sent_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?)",
                ticketId, action, key, status, attempts, at, lastError, recipientId,
                recipientId == null ? null : "{\"ticketNo\":\"T20261106990\"}", at, at, sentAt);
    }
}
