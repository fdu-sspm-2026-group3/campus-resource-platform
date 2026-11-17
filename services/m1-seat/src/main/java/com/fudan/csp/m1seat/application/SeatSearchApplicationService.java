package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.*;
import com.fudan.csp.m1seat.infrastructure.DspaceSearchClient;
import com.fudan.csp.m1seat.infrastructure.SeatSearchRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class SeatSearchApplicationService {
    public record VisibleRoom(long roomId,String name,String location,List<OpenWindow> openWindows,int availableSeatCount) {}
    private final DspaceSearchClient space;
    private final SeatSearchRepository repository;
    private final SeatSearchService search=new SeatSearchService();
    public SeatSearchApplicationService(DspaceSearchClient space,SeatSearchRepository repository) {
        this.space=space; this.repository=repository;
    }
    public List<SeatSearchResult> search(SeatSearchCriteria q,Jwt jwt,String trace) {
        long department=department(jwt);
        var room=space.room(q.roomId(),jwt,trace);
        if(!visible(room,department)) {
            throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","不可查询其他院系的专属自习室");
        }
        if(!room.active()) return List.of();
        return available(q,room,space.windows(q,jwt,trace),jwt,trace);
    }

    public List<VisibleRoom> rooms(Instant from,Instant to,Jwt jwt,String trace) {
        if(from==null || to==null || !from.isBefore(to)) throw new IllegalArgumentException("非法查询时段");
        long department=department(jwt);
        List<VisibleRoom> result=new ArrayList<>();
        for(var room:space.rooms(jwt,trace)) {
            if(!room.active() || !visible(room,department)) continue;
            if(room.location()==null) throw SearchFailure.upstream();
            var criteria=new SeatSearchCriteria(room.id(),from,to,null,null,null);
            var windows=space.windows(criteria,jwt,trace);
            int count=available(criteria,room,windows,jwt,trace).size();
            result.add(new VisibleRoom(room.id(),room.name(),room.location(),windows,count));
        }
        return List.copyOf(result);
    }

    private List<SeatSearchResult> available(SeatSearchCriteria q,DspaceSearchClient.Room room,
            List<OpenWindow> windows,Jwt jwt,String trace) {
        if(room.floor()==null) throw SearchFailure.upstream();
        var seats=space.seats(q.roomId(),jwt,trace);
        var state=repository.state(q);
        var candidates=seats.stream().map(s->new SeatSearchCandidate(s.id(),q.roomId(),s.number(),
                room.floor(),room.capacity(),s.socket(),s.active(),room.active(),windows,state.blocks(),
                state.reservations().getOrDefault(s.id(),List.of()))).toList();
        return search.search(q,candidates);
    }

    private static boolean visible(DspaceSearchClient.Room room,long department) {
        return room.visibility().equals("CAMPUS") || room.departmentId()==department;
    }

    private static long department(Jwt jwt) {
        try {
            long department=Long.parseLong(String.valueOf(jwt.getClaims().get("departmentId")));
            if(department>0) return department;
        } catch(NumberFormatException ignored) {
            // The signed token must carry a positive department for the student search scope.
        }
        throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","身份缺少有效院系信息");
    }
}
