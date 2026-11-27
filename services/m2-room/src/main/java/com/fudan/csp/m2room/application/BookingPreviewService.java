package com.fudan.csp.m2room.application;

import com.fudan.csp.m2room.infrastructure.IdentityAuthorizationClient;
import com.fudan.csp.m2room.infrastructure.SubmissionChecksClient;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

/** 只读预检复用提交规则，后续提交仍重新校验，不能将预检当作占用承诺。 */
@Service
public class BookingPreviewService {
    private final IdentityAuthorizationClient identity;
    private final SubmissionChecksClient checks;
    private final ApprovalRuleSelector selector;
    public BookingPreviewService(IdentityAuthorizationClient identity, SubmissionChecksClient checks, ApprovalRuleSelector selector) {
        this.identity=identity; this.checks=checks; this.selector=selector;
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
        return Map.of("roomId",roomId,"room",room,"maxMinutes",duration.minutes(),"bookable",true,
                "approvalChain",selection.nodes().stream().map(n->Map.of("level",n.level(),
                        "approverId",n.approver(),"timeoutMinutes",n.timeout())).toList());
    }
}
