package com.fudan.csp.m1seat.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.*;
import com.fudan.csp.m1seat.infrastructure.*;
import java.time.*;
import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class RoomBlockService {
    private final RoomBlockRepository repository;
    private final RoomBlockCallerPolicy callers;
    private final ReservationCreationRepository roomLocks;
    private final DspaceSearchClient space;
    private final Clock clock;
    public RoomBlockService(RoomBlockRepository repository,RoomBlockCallerPolicy callers,
            ReservationCreationRepository roomLocks,DspaceSearchClient space,Clock clock) {
        this.repository=repository; this.callers=callers; this.roomLocks=roomLocks; this.space=space; this.clock=clock;
    }
    @Transactional(isolation=Isolation.READ_COMMITTED,timeout=40)
    public JsonNode block(Block q,String key,String caller,Jwt jwt,String trace) {
        String operator=callers.authorize(q.source(),caller,jwt);
        validateKey(q.source(),q.sourceRef(),"block",key);
        repository.lockSource(q.source(),q.sourceRef());
        String hash=repository.hash(q);
        var replay=repository.replay("block",key,hash);
        if(replay.isPresent()) return replay.get();
        if(repository.find(q.source(),q.sourceRef()).isPresent())
            throw new SearchFailure(409,"ROOM_BLOCK_SOURCE_CONFLICT","该来源业务单号已有阻断生命周期");
        space.room(q.roomId(),jwt,trace);
        var seats=space.seats(q.roomId(),jwt,trace).stream().filter(DspaceSearchClient.Seat::active).toList();
        roomLocks.lockRoom(q.roomId());
        Instant now=clock.instant(); long id=repository.insert(q,key,now);
        for(var seat:seats) repository.log(seat.id(),q.roomId(),null,blockedStatus(q.source()),q.source(),q.sourceRef(),
                q.reason(),operator+":"+q.requestedBy(),now);
        return repository.complete("block",key,hash,Map.of("blockId",id,"roomId",q.roomId(),"affectedSeatCount",seats.size(),
                "status","ACTIVE","source",q.source().name(),"sourceRef",q.sourceRef(),"alreadyApplied",false,
                "stateLogCount",seats.size()),now,trace);
    }
    static void validateKey(Source source,String ref,String operation,String key) {
        if(key==null || key.length()>128 || !key.equals(source+":"+ref+":"+operation))
            throw new IllegalArgumentException("幂等键须与来源、业务单号和操作一致");
    }
    static String blockedStatus(Source source) {
        return source==Source.M2_APPROVAL?"BLOCKED_BY_APPROVAL":"BLOCKED_BY_MAINTENANCE";
    }
}
