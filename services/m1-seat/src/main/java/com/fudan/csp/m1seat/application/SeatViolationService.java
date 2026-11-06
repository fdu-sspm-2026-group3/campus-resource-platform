package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.ViolationBanPolicy;
import com.fudan.csp.m1seat.infrastructure.BookingConfigClient;
import com.fudan.csp.m1seat.infrastructure.DspaceSearchClient;
import com.fudan.csp.m1seat.infrastructure.SeatViolationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class SeatViolationService {
    public record Violation(long violationId,long reservationId,long userId,long roomId,long seatId,
                            String roomName,String seatNo,String reason,Instant occurredAt) {}
    public record ViolationPage(List<Violation> items,int page,int size,long total) {}
    private final SeatViolationRepository repository;
    private final DspaceSearchClient space;
    private final BookingConfigClient config;
    private final Clock clock;
    public SeatViolationService(SeatViolationRepository repository,DspaceSearchClient space,BookingConfigClient config,Clock clock) {
        this.repository=repository; this.space=space; this.config=config; this.clock=clock;
    }

    ViolationBanPolicy policy(Jwt jwt,String trace) {
        return new ViolationBanPolicy(config.positiveInteger("m1.violation.limit",jwt,trace),
                config.positiveInteger("m1.violation.ban-days",jwt,trace));
    }
    Optional<Instant> suspension(long user,ViolationBanPolicy policy) {
        Instant now=clock.instant();
        return policy.suspendedUntil(repository.events(user,now),now);
    }
    void lockUser(long user) {repository.lockUser(user);}
    static SearchFailure suspended(Instant end) {
        return new SearchFailure(403,"SEAT_VIOLATION_LIMIT_REACHED","违约达到阈值，暂不能创建预约",
                Map.of("suspendedUntil",end.toString()));
    }

    public ViolationPage list(Long filter,int page,int size,Jwt jwt,String trace) {
        long currentUser=subject(jwt);
        Object claim=jwt.getClaims().get("permissions");
        var permissions=claim instanceof Collection<?> values?values:List.of();
        boolean readAll=permissions.contains("SEAT_VIOLATION_READ_ALL");
        if(!readAll && !permissions.contains("SEAT_BOOK")) throw forbidden();
        if((filter!=null && filter<1) || page<0 || size<1 || size>100)
            throw new IllegalArgumentException("用户或分页参数非法");
        if(!readAll && filter!=null && filter!=currentUser) throw forbidden();
        Long user=readAll?filter:Long.valueOf(currentUser);
        var result=repository.page(user,page,size);
        // The local page transaction has ended before any fallback HTTP call.
        Map<Long,DspaceSearchClient.Room> rooms=new HashMap<>();
        Map<Long,DspaceSearchClient.LocatedSeat> seats=new HashMap<>();
        List<Violation> items=new ArrayList<>();
        for(var row:result.items()) {
            String roomName=row.roomName(),seatNo=row.seatNo();
            try {
                if(roomName==null || roomName.isBlank())
                    roomName=rooms.computeIfAbsent(row.room(),id->space.room(id,jwt,trace)).name();
                if(seatNo==null || seatNo.isBlank()) {
                    var located=seats.computeIfAbsent(row.seat(),id->space.seat(id,jwt,trace));
                    if(located.roomId()!=row.room()) throw SearchFailure.upstream();
                    seatNo=located.seat().number();
                }
            } catch(SearchFailure e) {
                if(e.status()==404) throw SearchFailure.upstream();
                throw e;
            }
            items.add(new Violation(row.id(),row.reservation(),row.user(),row.room(),row.seat(),roomName,seatNo,
                    row.reason(),row.occurred()));
        }
        return new ViolationPage(List.copyOf(items),page,size,result.total());
    }
    private static long subject(Jwt jwt) {
        try {
            long user=Long.parseLong(jwt.getSubject());
            if(user>0) return user;
        } catch(NumberFormatException ignored) {
            // An invalid signed subject is a permission failure, not a malformed query.
        }
        throw forbidden();
    }
    private static SearchFailure forbidden() {
        return new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","没有权限查询该违约记录");
    }
}
