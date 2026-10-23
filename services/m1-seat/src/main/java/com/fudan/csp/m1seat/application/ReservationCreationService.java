package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.*;
import com.fudan.csp.m1seat.infrastructure.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class ReservationCreationService {
    private final ReservationCreationRepository repository;
    private final SeatSearchRepository stateRepository;
    private final DspaceSearchClient space;
    private final BookingConfigClient config;
    private final Clock clock;
    private final BookingTimePolicy time=new BookingTimePolicy();
    private final AvailabilityCalculator availability=new AvailabilityCalculator();
    public ReservationCreationService(ReservationCreationRepository repository,SeatSearchRepository stateRepository,
            DspaceSearchClient space,BookingConfigClient config,Clock clock) {
        this.repository=repository; this.stateRepository=stateRepository; this.space=space; this.config=config; this.clock=clock;
    }
    // READ_COMMITTED ensures a waiter sees the preceding transaction's committed booking after acquiring the lock.
    @Transactional(isolation=Isolation.READ_COMMITTED,timeout=30)
    public ReservationCreated create(ReservationCommand q,String key,Jwt jwt,String trace) {
        Object permissions=jwt.getClaims().get("permissions");
        if(!(permissions instanceof Collection<?> list) || !list.contains("SEAT_BOOK")) throw forbidden();
        long user=positiveIdentity(jwt.getSubject()),department=positiveIdentity(jwt.getClaims().get("departmentId"));
        if(key==null || key.isBlank() || key.length()>128) throw new IllegalArgumentException("缺失或非法幂等键");
        String hash=fingerprint(q);
        repository.lockRequest(user,key);
        var receipt=repository.receipt(user,key);
        if(receipt.isPresent()) {
            if(!receipt.get().hash().equals(hash)) throw new SearchFailure(409,
                    "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY","相同请求键不能用于不同预约");
            return receipt.get().response();
        }
        if(!time.wholeHours(q)) throw new SearchFailure(400,"BOOKING_NOT_ON_HOUR","预约须从整点开始且为整数小时");
        int max=config.positiveInteger("m1.booking.max-hours",jwt,trace);
        if(!time.withinLimit(q,max)) throw new SearchFailure(400,"BOOKING_DURATION_EXCEEDED","预约时长超过当前上限");
        int checkin=config.positiveInteger("m1.checkin.window-minutes",jwt,trace);
        if(q.reuseFromReservationId()!=null && !repository.matchesHistory(q.reuseFromReservationId(),user,q))
            throw new SearchFailure(404,"RESOURCE_NOT_FOUND","历史预约不存在或座位、时长不匹配");
        var located=space.seat(q.seatId(),jwt,trace);
        var room=space.room(located.roomId(),jwt,trace);
        if(!room.visibility().equals("CAMPUS") && room.departmentId()!=department) throw forbidden();
        repository.lockRoom(room.id());
        var criteria=new SeatSearchCriteria(room.id(),q.timeFrom(),q.timeTo(),null,null,null);
        var windows=room.active() && located.seat().active() && time.sameOpeningDay(q)
                ?space.windows(criteria,jwt,trace):List.<OpenWindow>of();
        var state=stateRepository.state(criteria);
        var decision=availability.evaluate(new AvailabilityContext(new SeatSnapshot(q.seatId(),located.seat().active()),
                new RoomSnapshot(room.id(),room.active()),q.timeFrom(),q.timeTo(),windows,state.blocks(),
                state.reservations().getOrDefault(q.seatId(),List.of())));
        if(!decision.bookable()) throw new SearchFailure(409,decision.errorCode(),"该时段座位不可预约",decision.details());
        Instant now=clock.instant();
        long id=repository.insert(user,room.id(),q,now);
        var result=new ReservationCreated(id,q.seatId(),room.id(),room.name(),located.seat().number(),located.seat().socket(),
                q.timeFrom(),q.timeTo(),"RESERVED",q.timeFrom().plusSeconds(checkin*60L));
        repository.log(user,result,now);
        repository.saveReceipt(user,key,hash,result,now);
        return result;
    }
    private static long positiveIdentity(Object claim) {
        try { long id=Long.parseLong(String.valueOf(claim)); if(id>0) return id; }
        catch(NumberFormatException e) { /* Invalid signed identity claims are not request parameters. */ }
        throw forbidden();
    }
    private static SearchFailure forbidden() {
        return new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","身份信息或预约权限不足");
    }
    private static String fingerprint(ReservationCommand q) {
        String value=q.seatId()+"|"+q.timeFrom()+"|"+q.timeTo()+"|"+q.reuseFromReservationId();
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
