package com.fudan.csp.m2room.application;

import com.fudan.csp.m2room.infrastructure.IdentityAuthorizationClient;
import com.fudan.csp.m2room.infrastructure.SubmissionChecksClient;
import com.fudan.csp.m2room.infrastructure.ParticipantNamesClient;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

/** 只读预检复用提交规则，后续提交仍重新校验，不能将预检当作占用承诺。 */
@Service
public class BookingPreviewService {
    private final IdentityAuthorizationClient identity;
    private final SubmissionChecksClient checks;
    private final ApprovalRuleSelector selector;
    private final ParticipantNamesClient people;
    public BookingPreviewService(IdentityAuthorizationClient identity, SubmissionChecksClient checks,
            ApprovalRuleSelector selector, ParticipantNamesClient people) {
        this.identity=identity; this.checks=checks; this.selector=selector; this.people=people;
    }
    public Map<String,Object> preview(Jwt jwt, long roomId, Instant from, Instant to, String purpose, String trace) {
        ApprovalRulesService.require(identity.authorize(jwt,"ROOM_BOOKING_SUBMIT",trace));
        if (roomId<1 || from==null || to==null || !from.isBefore(to) || purpose==null || purpose.isBlank())
            throw BookingFailure.invalid();
        BookingRequest.requireWindow(from,to);
        var request=new BookingRequest(roomId,from.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate(),
                from,to,purpose.strip(),1,"预检不存储联系方式");
        var room=checks.room(roomId,jwt.getTokenValue(),trace);
        var duration=checks.duration(roomId,jwt.getTokenValue(),trace);
        request.requireDuration(duration.minutes());
        var selection=selector.select(request,room);
        checks.availability(request,trace);
        var ids=selection.nodes().stream().map(ApprovalRuleSelector.Node::approver)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        var names=new HashMap<Long,String>();
        if (people.names(ids,trace).get("items") instanceof java.util.List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?,?> label && label.get("id") instanceof Long id
                        && label.get("displayName") instanceof String name) names.put(id,name);
            }
        }
        var result=new HashMap<String,Object>(Map.of("roomId",roomId,"room",room,
                "maxMinutes",duration.minutes(),"bookable",true));
        if (selection.legacyVersion()!=null) result.put("legacyVersion",selection.legacyVersion());
        if (selection.ruleVersion()!=null) {
            result.put("ruleVersion",selection.ruleVersion());
            result.put("ruleId",selection.ruleId());
        }
        result.put("approvalChain",selection.nodes().stream().map(n -> {
            var node=new HashMap<String,Object>(Map.of("level",n.level(),"approverId",n.approver(),
                    "timeoutMinutes",n.timeout()));
            if (names.containsKey(n.approver())) node.put("approverDisplayName",names.get(n.approver()));
            return node;
        }).toList());
        return result;
    }
}
