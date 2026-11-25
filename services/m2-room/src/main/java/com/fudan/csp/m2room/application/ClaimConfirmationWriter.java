package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.infrastructure.BookingOutboxRepository;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository;
import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ClaimConfirmationWriter {
    private final BookingOutboxRepository outbox;
    private final BookingWorkflowRepository bookings;
    private final WorkflowNodes nodes;
    public ClaimConfirmationWriter(BookingOutboxRepository outbox, BookingWorkflowRepository bookings, WorkflowNodes nodes) {
        this.outbox = outbox; this.bookings = bookings; this.nodes = nodes;
    }
    @Transactional
    public boolean complete(BookingOutboxRepository.Row row, boolean conflict, JsonNode response, Instant now) {
        var b = bookings.lock(row.bookingId());
        if (!outbox.sent(row, now)) return false;
        if ("CLAIM_ROOM".equals(row.action()) && "APPROVAL_PENDING_SYNC".equals(b.status())) {
            String target = conflict ? "REJECTED" : "APPROVED";
            nodes.updateBooking(b, target, null, now);
            // The approved node remains the approval fact; the system records resource confirmation separately.
            if (conflict) nodes.record(b, "SYNC_FAILED", null, "M1确认申请时段资源冲突", target,
                    java.util.UUID.randomUUID().toString(), response, now);
            else nodes.record(b, "SYNC_CONFIRMED", null, null, target,
                    java.util.UUID.randomUUID().toString(), null, now);
        }
        return true;
    }
}
