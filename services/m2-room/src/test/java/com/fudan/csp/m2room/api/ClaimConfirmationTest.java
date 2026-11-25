package com.fudan.csp.m2room.api;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.fudan.csp.m2room.application.BookingWritebackDispatcher;
import static org.assertj.core.api.Assertions.assertThat;

class ClaimConfirmationTest extends CompleteWorkflowFixture {
    @Autowired BookingWritebackDispatcher dispatcher;
    @Test void req_x_003_unknownClaimKeepsPendingAndImmutable202ThenConfirms() throws Exception {
        long id = submit("unknown");
        loseResponse = true;
        var first = ok(action(id, 20, "approve", "claim", Map.of()), 202);
        assertThat(first.path("details").path("status").asText()).isEqualTo("APPROVAL_PENDING_SYNC");
        assertThat(detail(id).path("status").asText()).isEqualTo("APPROVAL_PENDING_SYNC");
        assertThat(detail(id).path("currentLevel").isMissingNode() || detail(id).path("currentLevel").isNull()).isTrue();
        assertThat(detail(id).path("approvalChain").get(0).path("status").asText()).isEqualTo("APPROVED");
        loseResponse = false;
        dispatcher.dispatchDue(NOW.plusSeconds(1));
        assertThat(detail(id).path("status").asText()).isEqualTo("APPROVED");
        assertThat(ok(action(id, 20, "approve", "claim", Map.of()), 202)).isEqualTo(first);
        assertThat(WRITES).allMatch(w -> !w.contains("room-blocks") || w.startsWith("/m1/room-blocks:claim:M2_APPROVAL:" + id + ":block"));
    }
    @Test void req_x_003_durableConflictRejectsAndPreserves409Receipt() throws Exception {
        long id = submit("conflict"); claimStatus = 409;
        var first = action(id, 20, "approve", "claim", Map.of());
        error(first, 409, "ROOM_TIME_CONFLICT");
        assertThat(detail(id).path("status").asText()).isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE action='SYNC_FAILED' AND actor_type='SYSTEM'",
                Integer.class)).isEqualTo(1);
        claimStatus = 200;
        assertThat(ok(action(id, 20, "approve", "claim", Map.of()), 409)).isEqualTo(JSON.readTree(first.getBody()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_writeback_outbox WHERE status='SENT'", Integer.class)).isEqualTo(1);
    }
    @Test void req_x_003_asyncConflictNeverRewritesOriginalAcceptedReceipt() throws Exception {
        long id = submit("late"); claimStatus = 503;
        var first = ok(action(id, 20, "approve", "claim", Map.of()), 202);
        claimStatus = 409; dispatcher.dispatchDue(NOW.plusSeconds(1));
        assertThat(detail(id).path("status").asText()).isEqualTo("REJECTED");
        assertThat(ok(action(id, 20, "approve", "claim", Map.of()), 202)).isEqualTo(first);
    }
    @Test void req_x_003_unrelated409AndWrongSuccessNeverFinalizeBusinessConflictOrApproval() throws Exception {
        for (String mode : java.util.List.of("OTHER_409", "ROOM", "REF", "STATUS")) {
            long id = submit(mode);
            claimStatus = mode.equals("OTHER_409") ? 409 : 200;
            claimCode = "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY";
            claimRoom = mode.equals("ROOM") ? 99 : 7;
            claimRef = mode.equals("REF") ? "other" : null;
            claimState = mode.equals("STATUS") ? "RELEASED" : "ACTIVE";
            ok(action(id, 20, "approve", mode, Map.of()), 202);
            assertThat(detail(id).path("status").asText()).isEqualTo("APPROVAL_PENDING_SYNC");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_record WHERE booking_id=? AND action='SYNC_FAILED'",
                    Integer.class, id)).isZero();
            claimStatus = 200; claimRoom = 7; claimRef = null; claimState = "ACTIVE";
        }
    }
}
