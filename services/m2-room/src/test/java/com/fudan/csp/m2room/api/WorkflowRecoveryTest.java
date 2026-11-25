package com.fudan.csp.m2room.api;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.fudan.csp.m2room.application.WorkflowNodes;
import static org.assertj.core.api.Assertions.assertThat;

class WorkflowRecoveryTest extends CompleteWorkflowFixture {
    @Autowired WorkflowNodes nodes;
    @Autowired org.springframework.context.ApplicationContext context;
    @Test void req_m2_005_actualSchedulerAndConcurrentExpiryHaveOneSystemEvent() throws Exception {
        rules("expiry", rule("ANY", "ANY", 1, 1, 240, 2));
        long id = submit("expiry"); INSTANT.set(NOW.plusSeconds(120));
        var pool = Executors.newFixedThreadPool(2);
        try {
            var jobs = List.of(pool.submit(() -> nodes.expireDue()), pool.submit(() -> nodes.expireDue()));
            int count = 0;
            for (var job : jobs) count += job.get(20, TimeUnit.SECONDS);
            assertThat(count).isEqualTo(1);
            assertThat(detail(id).path("status").asText()).isEqualTo("EXPIRED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action='EXPIRED'", Integer.class)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }
    @Test void req_m2_009_persistentEventsRecoverViaRealHttpWithoutDuplicateClaims() throws Exception {
        long id = submit("events");
        var beans = context.getBeansOfType(Object.class).values().stream()
                .filter(b -> b.getClass().getSimpleName().equals("WorkflowEventDispatcher")).toList();
        assertThat(beans).hasSize(1);
        var dispatcher = beans.get(0);
        var method = dispatcher.getClass().getMethod("dispatchDue", java.time.Instant.class);
        eventStatus = 503;
        method.invoke(dispatcher, NOW);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE status='PENDING'", Integer.class)).isEqualTo(3);
        eventStatus = 202; WRITES.clear();
        method.invoke(dispatcher, NOW.plusSeconds(30));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE status='SENT'", Integer.class)).isEqualTo(3);
        assertThat(WRITES.stream().filter(w -> w.startsWith("audit:")).count()).isEqualTo(1);
        assertThat(WRITES.stream().filter(w -> w.startsWith("notify:")).count()).isEqualTo(2);
        method.invoke(dispatcher, NOW.plusSeconds(60));
        assertThat(WRITES).hasSize(3);
    }
    @Test void req_x_007_concurrentEventDispatchersClaimEachEventOnlyOnce() throws Exception {
        submit("concurrent-events");
        var dispatcher = context.getBean(com.fudan.csp.m2room.application.WorkflowEventDispatcher.class);
        var pool = Executors.newFixedThreadPool(2);
        try {
            WRITES.clear();
            var one = pool.submit(() -> dispatcher.dispatchDue(NOW));
            var two = pool.submit(() -> dispatcher.dispatchDue(NOW));
            assertThat(one.get(20, TimeUnit.SECONDS) + two.get(20, TimeUnit.SECONDS)).isEqualTo(3);
            assertThat(WRITES.stream().filter(w -> w.startsWith("audit:")).count()).isEqualTo(1);
            assertThat(WRITES.stream().filter(w -> w.startsWith("notify:")).count()).isEqualTo(2);
        } finally { pool.shutdownNow(); }
    }
}
