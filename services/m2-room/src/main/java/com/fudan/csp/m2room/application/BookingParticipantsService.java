package com.fudan.csp.m2room.application;

import com.fudan.csp.m2room.infrastructure.ParticipantNamesClient;
import java.util.LinkedHashSet;
import java.util.Map;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class BookingParticipantsService {
    private final BookingWorkflowService workflow;
    private final ParticipantNamesClient names;
    public BookingParticipantsService(BookingWorkflowService workflow,ParticipantNamesClient names) {
        this.workflow=workflow;this.names=names;
    }
    public Map<String,Object> names(long id,Jwt jwt,String trace) {
        var booking=workflow.detail(id,jwt,trace);
        var ids=new LinkedHashSet<Long>();
        ids.add(booking.path("applicantId").asLong());
        for(String chain:java.util.List.of("approvalChain","cancellationChain"))
            for(var node:booking.path(chain)) {
                ids.add(node.path("approverId").asLong());
                if(node.path("assignedApproverId").canConvertToLong()) ids.add(node.path("assignedApproverId").asLong());
            }
        ids.removeIf(person->person<1);
        return names.names(ids,trace);
    }
}
