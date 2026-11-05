package com.fudan.csp.m1seat;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.fudan.csp.m1seat.RoomBlockFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @Testcontainers @Import(RoomBlockFixture.FixedTime.class)
class RoomBlockAuditHttpTest {
    static final RoomBlockFixture HTTP=new RoomBlockFixture();
    @Container @ServiceConnection static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        HTTP.properties(p); p.add("m1.audit.scheduling-enabled",()->"true"); p.add("m1.audit.poll-ms",()->"50");
    }
    @AfterAll static void stop(@Autowired com.fudan.csp.m1seat.infrastructure.RoomBlockAuditDispatcher dispatcher) {
        dispatcher.stop(); HTTP.close();
    }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @BeforeEach void prepare() { clear(jdbc); HTTP.reset(); }
    private void blockIt(String ref) throws Exception {
        mvc.perform(post("/api/m1/v1/room-blocks:block").contentType("application/json")
                .content(block("M3_MAINTENANCE",ref,null,null)).header("Authorization","Bearer "+HTTP.token("300",300))
                .header("X-Caller-Service","m3-ticket").header("Idempotency-Key","M3_MAINTENANCE:"+ref+":block"))
                .andExpect(status().isOk());
    }
    @Test void req_x_001_committedBlockAuditIsEventuallyDeliveredWithStableIdentity() throws Exception {
        blockIt("sent");
        assertThat(HTTP.auditSignal.await(5,TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->
                assertThat(jdbc.queryForObject("SELECT status FROM room_block_audit_outbox",String.class)).isEqualTo("SENT"));
        assertThat(HTTP.lastAudit).containsEntry("service","m1-seat").containsEntry("action","ROOM_BLOCKED")
                .containsEntry("resourceType","ROOM_BLOCK").containsEntry("actorType","SYSTEM");
        assertThat(HTTP.auditKey).isEqualTo(HTTP.lastAudit.get("eventId"));
        assertThat(HTTP.auditBearer).isEqualTo("Bearer fixture-audit-token");
        assertThat(jdbc.queryForObject("SELECT payload::text FROM room_block_audit_outbox",String.class))
                .doesNotContain("fixture-audit-token");
    }
    @Test void req_x_006_auditOutageDoesNotRollbackBlockAndRetriesRemainDurable() throws Exception {
        HTTP.auditStatus=500; HTTP.auditSignal=new CountDownLatch(3);
        blockIt("retry");
        assertThat(HTTP.auditSignal.await(5,TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->
                assertThat(jdbc.queryForObject("SELECT attempts FROM room_block_audit_outbox",Integer.class)).isOne());
        assertThat(jdbc.queryForObject("SELECT status FROM room_block",String.class)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT status FROM room_block_audit_outbox",String.class)).isEqualTo("PENDING");
        String event=String.valueOf(HTTP.lastAudit.get("eventId"));
        HTTP.auditStatus=202;
        jdbc.update("UPDATE room_block_audit_outbox SET next_attempt_at=?",Timestamp.from(NOW));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->
                assertThat(jdbc.queryForObject("SELECT status FROM room_block_audit_outbox",String.class)).isEqualTo("SENT"));
        blockIt("retry");
        assertThat(HTTP.acceptedEvents).containsExactly(event);
        assertThat(HTTP.auditCalls.get()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_block_audit_outbox",Integer.class)).isOne();
    }
    @Test void req_x_002_releaseAndBlockHaveSeparateExactlyOnceAuditEvents() throws Exception {
        HTTP.auditSignal=new CountDownLatch(2); blockIt("lifecycle");
        mvc.perform(post("/api/m1/v1/room-blocks:release").contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("source","M3_MAINTENANCE","sourceRef","lifecycle","reason","结束")))
                .header("Authorization","Bearer "+HTTP.token("300",300)).header("X-Caller-Service","m3-ticket")
                .header("Idempotency-Key","M3_MAINTENANCE:lifecycle:release")).andExpect(status().isOk());
        assertThat(HTTP.auditSignal.await(5,TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM room_block_audit_outbox WHERE status='SENT'",Integer.class)).isEqualTo(2));
        assertThat(HTTP.acceptedEvents).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT status FROM room_block",String.class)).isEqualTo("RELEASED");
    }
}
