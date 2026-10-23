package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.*;
import com.fudan.csp.m1seat.infrastructure.DspaceSearchClient;
import com.fudan.csp.m1seat.infrastructure.SeatSearchRepository;
import java.util.List;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class SeatSearchApplicationService {
    private final DspaceSearchClient space;
    private final SeatSearchRepository repository;
    private final SeatSearchService search=new SeatSearchService();
    public SeatSearchApplicationService(DspaceSearchClient space,SeatSearchRepository repository) {
        this.space=space; this.repository=repository;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public List<SeatSearchResult> search(SeatSearchCriteria q,Jwt jwt,String trace) {
        long department;
        Object departmentClaim=jwt.getClaims().get("departmentId");
        try { department=Long.parseLong(String.valueOf(departmentClaim)); }
        catch(NumberFormatException e) { department=0; }
        if(department<1) throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","身份缺少有效院系信息");
        var room=space.room(q.roomId(),jwt,trace);
        if(!room.visibility().equals("CAMPUS") && room.departmentId()!=department) {
            throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","不可查询其他院系的专属自习室");
        }
        if(!room.active()) return List.of();
        if(room.floor()==null) throw SearchFailure.upstream();
        var seats=space.seats(q.roomId(),jwt,trace);
        var windows=space.windows(q,jwt,trace);
        var state=repository.state(q);
        var candidates=seats.stream().map(s->new SeatSearchCandidate(s.id(),q.roomId(),s.number(),
                room.floor(),room.capacity(),s.socket(),s.active(),room.active(),windows,state.blocks(),
                state.reservations().getOrDefault(s.id(),List.of()))).toList();
        return search.search(q,candidates);
    }
}
