package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.ManagementException;
import com.fudan.csp.m3ticket.domain.ticket.DispatchCommand;
import com.fudan.csp.m3ticket.domain.ticket.TicketStateChange;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository;
import org.springframework.stereotype.Service;

@Service
public class AutoDispatchService {
    private final RepairerService repairers;
    private final DispatchTicketService dispatch;
    private final TicketWorkflowRepository workflow;
    public AutoDispatchService(RepairerService repairers, DispatchTicketService dispatch, TicketWorkflowRepository workflow) {
        this.repairers = repairers; this.dispatch = dispatch; this.workflow = workflow;
    }
    public TicketStateChange auto(long id, long actor, String note, boolean reassign, String key, String raw, String trace) {
        if (workflow.findTransitionByIdempotencyKey(key).isPresent()) return dispatch.replayAuto(id, actor, reassign, key, raw);
        var candidates = repairers.candidates(id, trace);
        if (candidates.size() != 1) {
            throw new ManagementException(ErrorCode.CONFLICT, 409,
                    candidates.isEmpty() ? "没有当前合格的匹配维修人员" : "匹配到多位维修人员，请人工选择");
        }
        return dispatch.dispatch(new DispatchCommand(id, candidates.get(0).userId(), note, reassign, actor), key, raw);
    }
}
