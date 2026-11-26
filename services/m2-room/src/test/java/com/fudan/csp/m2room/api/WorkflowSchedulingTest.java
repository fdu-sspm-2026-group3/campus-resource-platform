package com.fudan.csp.m2room.api;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import java.time.Duration;

@TestPropertySource(properties = {
    "csp.room.workflow-scheduling-enabled=true",
    "csp.room.workflow-poll-ms=50"
})
class WorkflowSchedulingTest extends CompleteWorkflowFixture {
    @Test void req_m2_005_actualSpringSchedulerExpiresFromInjectedClockExactlyOnce() throws Exception {
        rules("scheduled", rule("ANY", "ANY", 1, 1, 240, 1));
        long id = submit("scheduled");
        INSTANT.set(NOW.plusSeconds(60));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT status FROM room_booking WHERE id=?", String.class, id))
                        .isEqualTo("EXPIRED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action='EXPIRED'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_writeback_outbox", Integer.class)).isZero();
    }
}
