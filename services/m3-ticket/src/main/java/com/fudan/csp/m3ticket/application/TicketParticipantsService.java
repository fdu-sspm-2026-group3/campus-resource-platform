package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.infrastructure.ParticipantNamesClient;
import java.util.LinkedHashSet;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class TicketParticipantsService {
    private final TicketQueryService queries;
    private final ParticipantNamesClient names;
    public TicketParticipantsService(TicketQueryService queries,ParticipantNamesClient names) {
        this.queries=queries;this.names=names;
    }
    public Map<String,Object> names(long ticket,long actor,boolean admin,String trace) {
        var row=queries.detail(ticket,actor,admin).row();
        var ids=new LinkedHashSet<Long>();ids.add(row.reporterId());
        if(row.assigneeId()!=null) ids.add(row.assigneeId());
        return names.names(ids,trace);
    }
}
