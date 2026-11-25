package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.Source;
import com.fudan.csp.m1seat.infrastructure.RoomServiceAuthorization;
import java.util.Collection;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/** Service identities are an allowlist of verified subjects, never a caller-controlled header alone. */
@Component
public class RoomBlockCallerPolicy {
    private final String m2,m3;
    private final RoomServiceAuthorization current;
    public RoomBlockCallerPolicy(@Value("${m1.room-blocks.m2-subject:}") String m2,
            @Value("${m1.room-blocks.m3-subject:}") String m3) { this(m2,m3,null); }
    @org.springframework.beans.factory.annotation.Autowired
    public RoomBlockCallerPolicy(@Value("${m1.room-blocks.m2-subject:}") String m2,
            @Value("${m1.room-blocks.m3-subject:}") String m3, RoomServiceAuthorization current) {
        this.m2=m2; this.m3=m3; this.current=current;
    }
    public String authorize(Source source,String caller,Jwt jwt) {
        String expected=source==Source.M2_APPROVAL?m2:m3;
        String service=source==Source.M2_APPROVAL?"m2-room":"m3-ticket";
        if(expected.isBlank() || m2.equals(m3) || !expected.equals(jwt.getSubject()) || !service.equals(caller))
            throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","调用服务身份与阻断来源不匹配");
        if (current == null) throw SearchFailure.upstream();
        current.require(service, jwt);
        return service;
    }

    public Optional<Source> authorizeList(String caller, Jwt jwt) {
        // A configured service identity stays source-scoped even if its token also carries the read permission.
        if (!m2.isBlank() && m2.equals(jwt.getSubject())) {
            authorize(Source.M2_APPROVAL, caller, jwt);
            return Optional.of(Source.M2_APPROVAL);
        }
        if (!m3.isBlank() && m3.equals(jwt.getSubject())) {
            authorize(Source.M3_MAINTENANCE, caller, jwt);
            return Optional.of(Source.M3_MAINTENANCE);
        }
        if (jwt.getClaims().get("permissions") instanceof Collection<?> permissions
                && permissions.contains("SEAT_STATE_HISTORY_READ")) {
            return Optional.empty();
        }
        throw new SearchFailure(403, "FORBIDDEN_MISSING_PERMISSION", "缺少教室阻断查询权限");
    }
}
