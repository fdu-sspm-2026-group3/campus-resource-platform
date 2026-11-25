package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fudan.csp.m3ticket.application.DispatchTicketService;
import com.fudan.csp.m3ticket.application.TicketTransitionWriter;
import com.fudan.csp.m3ticket.domain.ticket.DispatchCommand;
import com.fudan.csp.m3ticket.domain.ticket.TicketAction;
import com.fudan.csp.m3ticket.domain.ticket.TransitionCommand;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@Testcontainers
class ConcurrentTransitionReplayTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired JdbcTemplate jdbc;
    @Autowired DispatchTicketService dispatch;
    @Autowired TicketTransitionWriter transitions;
    @BeforeEach void clear() { TicketFixture.clear(jdbc); }

    @Test void req_x_006_concurrentSameDispatchKeyReturnsOneNewAndOneReplay() throws Exception {
        long id = seed("REPORTED", null);
        concurrent(id, () -> dispatch.dispatch(new DispatchCommand(id, 3041L, null, false, 12L),
                "concurrent-dispatch", "{\"assigneeId\":3041}").alreadyProcessed());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id=?", Integer.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=?", Integer.class, id)).isEqualTo(2);
    }

    @Test void req_x_006_concurrentSameStartKeyDoesNotFailAfterWaitingForCommittedTransition() throws Exception {
        long id = seed("DISPATCHED", 3041L);
        concurrent(id, () -> transitions.apply(new TransitionCommand(id, 3041L, TicketAction.START, null),
                "concurrent-start", "{}").alreadyProcessed());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_transitions WHERE ticket_id=?", Integer.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE ticket_id=? AND action='BLOCK_ROOM'",
                Integer.class, id)).isEqualTo(1);
    }

    private void concurrent(long id, Callable<Boolean> operation) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try (Connection lock = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())) {
            lock.setAutoCommit(false);
            try (var statement = lock.prepareStatement("SELECT id FROM tickets WHERE id=? FOR UPDATE")) {
                statement.setLong(1, id);
                statement.executeQuery().close();
            }
            var first = pool.submit(() -> outcome(operation));
            var second = pool.submit(() -> outcome(operation));
            long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            long waiting = 0;
            while (waiting < 2 && System.nanoTime() < deadline) {
                waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()"
                        + " AND wait_event_type='Lock' AND query LIKE '%FROM tickets%' AND query LIKE '%FOR UPDATE%'",
                        Long.class);
                if (waiting < 2) Thread.sleep(20);
            }
            assertThat(waiting).as("Both requests must have read no receipt and be waiting for the real row lock").isEqualTo(2);
            lock.commit();
            var a = first.get(8, TimeUnit.SECONDS);
            var b = second.get(8, TimeUnit.SECONDS);
            assertThat(a.failure()).as("First concurrent request").isNull();
            assertThat(b.failure()).as("Second concurrent request must replay after lock acquisition").isNull();
            assertThat(java.util.List.of(a.replay(), b.replay())).containsExactlyInAnyOrder(false, true);
        } finally { pool.shutdownNow(); }
    }

    private Outcome outcome(Callable<Boolean> operation) {
        try { return new Outcome(operation.call(), null); }
        catch (Exception failure) { return new Outcome(null, failure); }
    }
    private record Outcome(Boolean replay, Exception failure) {}
    private long seed(String status, Long assignee) {
        return jdbc.queryForObject("INSERT INTO tickets(ticket_no,status,room_id,category,description,contact_phone,"
                + "reporter_id,assignee_id,dispatched_at) VALUES (?,?,?,?,?,?,12,?,"
                + "CASE WHEN ?='DISPATCHED' THEN CURRENT_TIMESTAMP ELSE NULL END) RETURNING id",
                Long.class, "T20261125001", status, 7, "LIGHTING", "真实行锁等待并发测试", "13800000000",
                assignee, status);
    }
}
