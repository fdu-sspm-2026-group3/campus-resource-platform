package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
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
 * 评价（REQ-M3-006）。
 *
 * <p>本类最重要的三条断言是把契约里三种"重复"分开：</p>
 * <ul>
 *   <li>同键同体 → 201 且 {@code alreadyProcessed=true}</li>
 *   <li>同键改体 → 409 {@code IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY}</li>
 *   <li>换键再评 → 409 {@code TICKET_ALREADY_RATED}</li>
 * </ul>
 *
 * <p>只测第一条会让实现"第二次直接更新分数"也能通过 —— 那违反了"每单只可评价一次"。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(TicketFixture.FixedTime.class)
class TicketRatingHttpTest {

    static final TicketFixture HTTP = new TicketFixture();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final long REPORTER = 12L;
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
    }

    @Test
    void req_m3_006_rateStoresScoreAndComment() throws Exception {
        long id = seedTicket("ACCEPTED");

        rate(id, "rating-1", String.valueOf(REPORTER), body(5, "当天就来修了，态度很好"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ticketId").value(id))
                .andExpect(jsonPath("$.rating.score").value(5))
                .andExpect(jsonPath("$.rating.comment").value("当天就来修了，态度很好"))
                .andExpect(jsonPath("$.alreadyProcessed").value(false));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT score, comment, rated_by FROM ticket_ratings WHERE ticket_id = ?", id);
        assertThat(row.get("score")).isEqualTo(5);
        assertThat(row.get("rated_by")).isEqualTo(REPORTER);
    }
    @Test void req_m3_006_detailReadsOriginalRatingAndKeepsRelatedPartyBoundary() throws Exception {
        long id=seedTicket("ACCEPTED");
        var first=TicketFixture.JSON.readTree(rate(id,"readback",String.valueOf(REPORTER),body(4,"处理及时"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("rating");
        String detail=mvc.perform(get("/api/m3/v1/tickets/{id}",id).header("Authorization","Bearer "+HTTP.token(""+REPORTER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rating.score").value(4))
                .andReturn().getResponse().getContentAsString();
        assertThat(TicketFixture.JSON.readTree(detail).path("rating")).isEqualTo(first);
        assertThat(detail).doesNotContain("idempotencyKey","requestFingerprint","ratedBy");
        mvc.perform(get("/api/m3/v1/tickets/{id}",id).header("Authorization","Bearer "+HTTP.token(""+OTHER)))
                .andExpect(status().isForbidden());
    }

    @Test
    void req_m3_006_rateReplayReturnsFirstResult() throws Exception {
        long id = seedTicket("ACCEPTED");

        rate(id, "rating-2", String.valueOf(REPORTER), body(4, "还行")).andExpect(status().isCreated());
        rate(id, "rating-2", String.valueOf(REPORTER), body(4, "还行"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.alreadyProcessed").value(true))
                .andExpect(jsonPath("$.rating.score").value(4));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_ratings WHERE ticket_id = ?",
                Integer.class, id)).isEqualTo(1);
    }

    @Test
    void req_m3_006_sameKeyDifferentBodyIsConflict() throws Exception {
        long id = seedTicket("ACCEPTED");

        rate(id, "rating-3", String.valueOf(REPORTER), body(4, "还行")).andExpect(status().isCreated());
        rate(id, "rating-3", String.valueOf(REPORTER), body(5, "改个分"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"));
    }

    @Test
    void req_m3_006_secondRatingWithNewKeyIsConflict() throws Exception {
        long id = seedTicket("ACCEPTED");

        rate(id, "rating-4", String.valueOf(REPORTER), body(4, "还行")).andExpect(status().isCreated());
        rate(id, "rating-5", String.valueOf(REPORTER), body(5, "再评一次"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TICKET_ALREADY_RATED"));
    }

    @Test
    void req_m3_006_rateRequiresAcceptedStatus() throws Exception {
        long id = seedTicket("COMPLETED");

        rate(id, "rating-6", String.valueOf(REPORTER), body(5, null))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE_TRANSITION"))
                .andExpect(jsonPath("$.details.requiredStatus").value("ACCEPTED"));
    }

    @Test
    void req_m3_006_rateIsReporterOnly() throws Exception {
        long id = seedTicket("ACCEPTED");

        rate(id, "rating-7", String.valueOf(OTHER), body(5, null))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
    }

    @Test
    void req_m3_006_rateValidatesScoreRange() throws Exception {
        long id = seedTicket("ACCEPTED");

        rate(id, "rating-8", String.valueOf(REPORTER), body(6, null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    // ---------------------------------------------------------------- 辅助方法

    private ResultActions rate(long ticketId, String key, String subject, Object body) throws Exception {
        return mvc.perform(post("/api/m3/v1/tickets/{id}/rating", ticketId)
                .header("Authorization", "Bearer " + HTTP.token(subject))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json(body)));
    }

    private long seedTicket(String status) {
        String ticketNo = "T20261106" + String.format("%03d", 600 + jdbc.queryForObject(
                "SELECT count(*) FROM tickets", Integer.class));
        OffsetDateTime now = OffsetDateTime.parse("2026-11-06T10:00:00+08:00");
        boolean accepted = "ACCEPTED".equals(status);
        jdbc.update("INSERT INTO tickets (ticket_no, status, room_id, category, description,"
                        + " contact_phone, reporter_id, assignee_id, repair_note, dispatched_at,"
                        + " started_at, completed_at, accepted_at)"
                        + " VALUES (?, ?, 7, 'LIGHTING', '3 号楼 302 投影仪无法开机', '13800000000', ?, 3041,"
                        + " ?, ?, ?, ?, ?)",
                ticketNo, status, REPORTER,
                accepted || "COMPLETED".equals(status) ? "已更换投影仪灯泡，测试通过" : null,
                now, now, accepted ? now : null, accepted ? now : null);
        return jdbc.queryForObject("SELECT id FROM tickets WHERE ticket_no = ?", Long.class, ticketNo);
    }

    private static Map<String, Object> body(Integer score, String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (score != null) {
            body.put("score", score);
        }
        if (comment != null) {
            body.put("comment", comment);
        }
        return body;
    }

    private static String json(Object value) {
        try {
            return TicketFixture.JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化测试请求体", e);
        }
    }
}
