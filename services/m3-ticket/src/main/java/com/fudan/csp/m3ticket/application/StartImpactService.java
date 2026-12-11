package com.fudan.csp.m3ticket.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fudan.csp.m3ticket.domain.InvalidArgumentException;
import com.fudan.csp.m3ticket.domain.ticket.IllegalStateTransitionException;
import com.fudan.csp.m3ticket.domain.ticket.NotAssigneeException;
import com.fudan.csp.m3ticket.domain.ticket.TicketAction;
import com.fudan.csp.m3ticket.domain.ticket.TicketNotFoundException;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.infrastructure.M1RoomBlockClient;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class StartImpactService {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Impact(long ticketId, long roomId, Long reservationCount, Instant checkedAt) {}

    private final TicketQueryRepository tickets;
    private final M1RoomBlockClient blocks;

    public StartImpactService(TicketQueryRepository tickets, M1RoomBlockClient blocks) {
        this.tickets = tickets;
        this.blocks = blocks;
    }

    public Impact preview(long id, long operator, String trace) {
        if (id < 1) throw new InvalidArgumentException("非法工单编号", Map.of("field", "id"));
        var ticket = tickets.findDetail(id).orElseThrow(() -> new TicketNotFoundException(id));
        if (ticket.assigneeId() == null || ticket.assigneeId() != operator) {
            throw new NotAssigneeException(id, operator);
        }
        var status = TicketStatus.valueOf(ticket.status());
        if (status != TicketStatus.DISPATCHED) {
            throw IllegalStateTransitionException.of(status, TicketAction.START);
        }
        return blocks.impact(ticket.roomId(), trace)
                .map(value -> new Impact(id, ticket.roomId(), value.reservationCount(), value.checkedAt()))
                .orElseGet(() -> new Impact(id, ticket.roomId(), null, null));
    }
}
