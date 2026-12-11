package com.fudan.csp.m1seat.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.*;
import com.fudan.csp.m1seat.domain.*;
import com.fudan.csp.m1seat.infrastructure.*;
import java.time.*;
import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class RoomBlockService {
    public record MaintenanceImpact(long roomId, long reservationCount, Instant checkedAt) {}
    private final RoomBlockRepository repository;
    private final RoomBlockCallerPolicy callers;
    private final ReservationCreationRepository roomLocks;
    private final DspaceSearchClient space;
    private final Clock clock;
    private final SeatSearchRepository states;
    private final MaintenanceRepository maintenance;
    private final AvailabilityCalculator availability=new AvailabilityCalculator();
    public RoomBlockService(RoomBlockRepository repository,RoomBlockCallerPolicy callers,
            ReservationCreationRepository roomLocks,DspaceSearchClient space,Clock clock,SeatSearchRepository states,
            MaintenanceRepository maintenance) {
        this.repository=repository; this.callers=callers; this.roomLocks=roomLocks; this.space=space; this.clock=clock; this.states=states;
        this.maintenance=maintenance;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoomBlockList list(long roomId, RoomBlockList.Status status, int page, int size, String caller, Jwt jwt) {
        var source = callers.authorizeList(caller, jwt);
        if (roomId < 1 || page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("教室或分页参数无效");
        }
        return repository.list(roomId, source.orElse(null), status, page, size);
    }

    public MaintenanceImpact maintenanceImpact(long roomId, String caller, Jwt jwt) {
        callers.authorize(Source.M3_MAINTENANCE, caller, jwt);
        if (roomId < 1) throw new IllegalArgumentException("非法教室编号");
        Instant now = clock.instant();
        return new MaintenanceImpact(roomId, maintenance.countImpact(roomId, now), now);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED,timeout=40)
    public JsonNode release(Release q,String key,String caller,Jwt jwt,String trace) {
        String operator=callers.authorize(q.source(),caller,jwt);
        validateKey(q.source(),q.sourceRef(),"release",key);
        repository.lockSource(q.source(),q.sourceRef());
        String hash=repository.hash(q);
        var replay=repository.replay("release",key,hash);
        if(replay.isPresent()) return replay.get();
        var target=repository.find(q.source(),q.sourceRef())
                .orElseThrow(()->new SearchFailure(404,"RESOURCE_NOT_FOUND","该来源的阻断不存在"));
        if(!target.status().equals("ACTIVE") || (target.from()==null)!=(target.to()==null))
            throw new SearchFailure(409,"CONFLICT","历史阻断状态缺少可重放结果或时段不完整，请核验");
        var seats=space.seats(target.roomId(),jwt,trace).stream().filter(DspaceSearchClient.Seat::active)
                .sorted(Comparator.comparingLong(DspaceSearchClient.Seat::id)).toList();
        roomLocks.lockRoom(target.roomId());
        // PostgreSQL按微秒保存，使用[now,now+1微秒)表达当前时点快照。
        Instant now=clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Instant from=target.from()==null?now:target.from(),to=target.to()==null?now.plusNanos(1000):target.to();
        repository.release(target.id(),now);
        var state=states.state(new SeatSearchCriteria(target.roomId(),from,to,null,null,null));
        List<Long> remaining=new ArrayList<>();
        for(var seat:seats) {
            var reservations=state.reservations().getOrDefault(seat.id(),List.of());
            var decision=availability.evaluateOccupancy(new AvailabilityContext(new SeatSnapshot(seat.id(),true),
                    new RoomSnapshot(target.roomId(),true),from,to,List.of(),state.blocks(),reservations));
            String after="AVAILABLE";
            if(!decision.bookable()) {
                remaining.add(seat.id());
                if(decision.errorCode().equals("SEAT_BLOCKED_BY_ROOM"))
                    after=blockedStatus(Source.valueOf(String.valueOf(decision.details().get("blockSource"))));
                else after=reservations.stream().anyMatch(r->r.status().equals("CHECKED_IN") && r.overlapsActive(from,to))
                        ?"CHECKED_IN":"RESERVED";
            }
            repository.log(seat.id(),target.roomId(),blockedStatus(q.source()),after,q.source(),q.sourceRef(),q.reason(),operator,now);
        }
        return repository.complete("release",key,hash,Map.of("blockId",target.id(),"roomId",target.roomId(),"status","RELEASED",
                "restoredSeatCount",seats.size()-remaining.size(),"stillBlockedSeats",remaining,"alreadyApplied",false),now,trace);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED,timeout=40)
    public JsonNode block(Block q,String key,String caller,Jwt jwt,String trace) {
        return applyBlock(q,key,caller,jwt,trace,false);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED,timeout=40)
    public JsonNode blockMaintenance(Block q,String key,String caller,Jwt jwt,String trace) {
        if(q.source()!=Source.M3_MAINTENANCE)
            throw new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","维修接口仅允许M3来源");
        return applyBlock(q,key,caller,jwt,trace,true);
    }
    private JsonNode applyBlock(Block q,String key,String caller,Jwt jwt,String trace,boolean protect) {
        String operator=callers.authorize(q.source(),caller,jwt);
        validateKey(q.source(),q.sourceRef(),"block",key);
        repository.lockSource(q.source(),q.sourceRef());
        // 使用有序结构，保证服务重启后请求摘要不受Map迭代顺序影响。
        String hash=protect?repository.hash(List.of(2,q)):repository.hash(q);
        repository.requireNoRejectedClaim(key,hash);
        var replay=repository.replay("block",key,hash);
        if(replay.isPresent()) return replay.get();
        if(repository.find(q.source(),q.sourceRef()).isPresent())
            throw new SearchFailure(409,"ROOM_BLOCK_SOURCE_CONFLICT","该来源业务单号已有阻断生命周期");
        var room=space.room(q.roomId(),jwt,trace);
        var seats=space.seats(q.roomId(),jwt,trace).stream().filter(DspaceSearchClient.Seat::active).toList();
        roomLocks.lockRoom(q.roomId());
        Instant now=clock.instant(); long id=repository.insert(q,key,now);
        for(var seat:seats) repository.log(seat.id(),q.roomId(),null,blockedStatus(q.source()),q.source(),q.sourceRef(),
                q.reason(),operator+":"+q.requestedBy(),now);
        var response=new LinkedHashMap<String,Object>(Map.of("blockId",id,"roomId",q.roomId(),"affectedSeatCount",seats.size(),
                "status","ACTIVE","source",q.source().name(),"sourceRef",q.sourceRef(),"alreadyApplied",false,
                "stateLogCount",seats.size()));
        if(protect) response.put("cancelledReservationCount",maintenance.protectRoom(q.roomId(),now,room.name(),trace));
        return repository.complete("block",key,hash,response,now,trace);
    }
    static void validateKey(Source source,String ref,String operation,String key) {
        if(key==null || key.length()>128 || !key.equals(source+":"+ref+":"+operation))
            throw new IllegalArgumentException("幂等键须与来源、业务单号和操作一致");
    }
    static String blockedStatus(Source source) {
        return source==Source.M2_APPROVAL?"BLOCKED_BY_APPROVAL":"BLOCKED_BY_MAINTENANCE";
    }
}
