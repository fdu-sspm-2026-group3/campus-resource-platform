package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.SeatStateHistory;
import com.fudan.csp.m1seat.infrastructure.*;
import java.time.Instant;
import java.util.Collection;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class SeatStateHistoryService {
    private final DspaceSearchClient space;
    private final SeatStateHistoryRepository repository;
    public SeatStateHistoryService(DspaceSearchClient space,SeatStateHistoryRepository repository) {
        this.space=space; this.repository=repository;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public SeatStateHistory history(long seat,Instant from,Instant to,Jwt jwt,String trace) {
        Object permissions=jwt.getClaims().get("permissions");
        if(!(permissions instanceof Collection<?> list) || !list.contains("SEAT_STATE_HISTORY_READ"))
            throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","缺少座位状态追溯权限");
        if(seat<1 || (from==null)!=(to==null) || (from!=null && !from.isBefore(to)))
            throw new IllegalArgumentException("座位或时间范围无效");
        var located=space.seat(seat,jwt,trace);
        var records=repository.entries(seat,from,to).stream().map(e->new SeatStateHistory.Change(e.occurredAt(),
                e.fromStatus(),e.toStatus(),e.source(),e.sourceRef(),e.reason(),e.operator())).toList();
        return new SeatStateHistory(seat,located.seat().number(),located.roomId(),records);
    }
}
