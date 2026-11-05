package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.domain.*;
import com.fudan.csp.m1seat.domain.RoomAvailabilityResult.Conflict;
import com.fudan.csp.m1seat.infrastructure.*;
import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class RoomAvailabilityService {
    private final RoomBlockCallerPolicy callerPolicy;
    private final DspaceSearchClient space;
    private final SeatSearchRepository repository;
    private final AvailabilityCalculator availability=new AvailabilityCalculator();
    public RoomAvailabilityService(RoomBlockCallerPolicy callerPolicy,DspaceSearchClient space,SeatSearchRepository repository) {
        this.callerPolicy=callerPolicy; this.space=space; this.repository=repository;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public RoomAvailabilityResult check(SeatSearchCriteria q,String caller,Jwt jwt,String trace) {
        callerPolicy.authorize(RoomBlockCommands.Source.M2_APPROVAL,caller,jwt);
        var room=space.room(q.roomId(),jwt,trace);
        var seats=space.seats(q.roomId(),jwt,trace);
        var windows=space.windows(q,jwt,trace);
        var state=repository.state(q);
        int total=Math.toIntExact(seats.stream().filter(DspaceSearchClient.Seat::active).count());
        var decision=availability.evaluateRoom(new RoomAvailabilityContext(new RoomSnapshot(room.id(),room.active()),
                total,q.from(),q.to(),windows,state.blocks(),state.reservations()));
        List<Conflict> conflicts=new ArrayList<>();
        decision.constraints().forEach(type->conflicts.add(Conflict.constraint(type)));
        decision.blocks().forEach(block->conflicts.add(new Conflict("ROOM_BLOCK",null,null,block.source(),block.sourceRef())));
        int occupied=decision.occupiedSeatIds().size();
        if(occupied>0) {
            Set<Long> ids=new HashSet<>(decision.occupiedSeatIds());
            var samples=seats.stream().filter(s->ids.contains(s.id())).sorted(Comparator.comparingLong(DspaceSearchClient.Seat::id))
                    .limit(5).map(DspaceSearchClient.Seat::number).toList();
            conflicts.add(new Conflict("SEAT_RESERVATION",occupied,samples,null,null));
        }
        return new RoomAvailabilityResult(room.id(),decision.bookable(),List.copyOf(conflicts),total,occupied);
    }
}
