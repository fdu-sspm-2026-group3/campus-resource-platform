package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.Source;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/** Service identities are an allowlist of verified subjects, never a caller-controlled header alone. */
@Component
public class RoomBlockCallerPolicy {
    private final String m2,m3;
    public RoomBlockCallerPolicy(@Value("${m1.room-blocks.m2-subject:}") String m2,
            @Value("${m1.room-blocks.m3-subject:}") String m3) { this.m2=m2; this.m3=m3; }
    public String authorize(Source source,String caller,Jwt jwt) {
        String expected=source==Source.M2_APPROVAL?m2:m3;
        String service=source==Source.M2_APPROVAL?"m2-room":"m3-ticket";
        if(expected.isBlank() || m2.equals(m3) || !expected.equals(jwt.getSubject()) || !service.equals(caller))
            throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","调用服务身份与阻断来源不匹配");
        return service;
    }
}
