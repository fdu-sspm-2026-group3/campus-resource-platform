package com.fudan.csp.m1seat.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.ViolationBanPolicy;
import com.fudan.csp.m1seat.infrastructure.BookingConfigClient;
import com.fudan.csp.m1seat.infrastructure.DspaceSearchClient;
import com.fudan.csp.m1seat.infrastructure.SeatViolationRepository;
import com.fudan.csp.m1seat.infrastructure.CurrentStatisticsPermission;
import com.fudan.csp.m1seat.infrastructure.ViolationReleaseRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SeatViolationService {
    public record Violation(long violationId,long reservationId,long userId,long roomId,long seatId,
                            String roomName,String seatNo,String reason,Instant occurredAt) {}
    public record ViolationPage(List<Violation> items,int page,int size,long total) {}
    public record RestrictionView(long userId,
            @JsonInclude(JsonInclude.Include.ALWAYS)
            ViolationBanPolicy.Restriction restriction) {}
    public record ReleaseCommand(long triggerViolationId,String reason) {}
    private final SeatViolationRepository repository;
    private final DspaceSearchClient space;
    private final BookingConfigClient config;
    private final Clock clock;
    private final CurrentStatisticsPermission permissions;
    private final ViolationReleaseRepository releases;
    private final TransactionTemplate transactions;
    public SeatViolationService(SeatViolationRepository repository,DspaceSearchClient space,BookingConfigClient config,Clock clock,
            CurrentStatisticsPermission permissions,ViolationReleaseRepository releases,PlatformTransactionManager manager) {
        this.repository=repository; this.space=space; this.config=config; this.clock=clock;
        this.permissions=permissions; this.releases=releases;
        transactions=new TransactionTemplate(manager); transactions.setTimeout(15);
        transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    ViolationBanPolicy policy(Jwt jwt,String trace) {
        return new ViolationBanPolicy(config.positiveInteger("m1.violation.limit",jwt,trace),
                config.positiveInteger("m1.violation.ban-days",jwt,trace));
    }
    Optional<Instant> suspension(long user,ViolationBanPolicy policy) {
        return restriction(user,policy).map(ViolationBanPolicy.Restriction::suspendedUntil);
    }
    private Optional<ViolationBanPolicy.Restriction> restriction(long user,ViolationBanPolicy policy) {
        return restriction(user,policy,clock.instant());
    }
    private Optional<ViolationBanPolicy.Restriction> restriction(long user,ViolationBanPolicy policy,Instant now) {
        return policy.restriction(repository.events(user,now),now);
    }
    public RestrictionView current(Long filter,Jwt jwt,String trace) {
        Long user=visibleUser(filter,jwt);
        if(user==null) user=subject(jwt);
        return new RestrictionView(user,restriction(user,policy(jwt,trace)).orElse(null));
    }
    public ViolationReleaseRepository.Result release(long user,String key,ReleaseCommand body,Jwt jwt,String trace) {
        final String permission="SEAT_VIOLATION_RELEASE";
        long actor=subject(jwt);
        if(jwt.hasClaim("service") || !claims(jwt).contains(permission)) throw forbidden();
        String reason=body==null || body.reason()==null?"":body.reason().strip();
        if(user<1 || key==null || key.isBlank() || key.length()>128 || body==null || body.triggerViolationId()<1
                || reason.isBlank() || reason.codePointCount(0,reason.length())>200 || reason.indexOf(0)>=0)
            throw new IllegalArgumentException("请填写有效的用户、限制编号和解除原因");
        permissions.require(jwt,trace,permission);
        var saved=releases.receipt(actor,key);
        if(saved.isPresent()) return replay(saved.get(),user,body,reason);
        var policy=policy(jwt,trace);
        return transactions.execute(s->{
            releases.lockIntent(actor,key);
            var existing=releases.receipt(actor,key);
            if(existing.isPresent()) return replay(existing.get(),user,body,reason);
            lockUser(user);
            var now=clock.instant();
            var current=restriction(user,policy,now).filter(item->item.triggerViolationId()==body.triggerViolationId())
                    .orElseThrow(()->new SearchFailure(409,"CONFLICT","预约限制已变化，请重新查询后处理"));
            return releases.save(user,actor,key,current,reason,now,trace);
        });
    }
    private static ViolationReleaseRepository.Result replay(ViolationReleaseRepository.Receipt saved,long user,
            ReleaseCommand body,String reason) {
        var result=saved.result();
        if(result.userId()!=user || result.triggerViolationId()!=body.triggerViolationId() || !saved.reason().equals(reason))
            throw new SearchFailure(409,"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY","同一请求键不能用于不同解除操作");
        return result;
    }
    void lockUser(long user) {repository.lockUser(user);}
    static SearchFailure suspended(Instant end) {
        return new SearchFailure(403,"SEAT_VIOLATION_LIMIT_REACHED","违约达到阈值，暂不能创建预约",
                Map.of("suspendedUntil",end.toString()));
    }

    private static Collection<?> claims(Jwt jwt) {
        return jwt.getClaims().get("permissions") instanceof Collection<?> values?values:List.of();
    }
    private static Long visibleUser(Long filter,Jwt jwt) {
        long currentUser=subject(jwt);
        boolean readAll=claims(jwt).contains("SEAT_VIOLATION_READ_ALL");
        if(!readAll && !claims(jwt).contains("SEAT_BOOK")) throw forbidden();
        if(filter!=null && filter<1) throw new IllegalArgumentException("用户编号无效");
        if(!readAll && filter!=null && filter!=currentUser) throw forbidden();
        return readAll?filter:Long.valueOf(currentUser);
    }
    public ViolationPage list(Long filter,int page,int size,Jwt jwt,String trace) {
        Long user=visibleUser(filter,jwt);
        if(page<0 || size<1 || size>100) throw new IllegalArgumentException("分页参数无效");
        var result=repository.page(user,page,size);
        // 结束本地查询事务后再回查缺失的教室或座位名称。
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
            // 不能使用无效的签名主体。
        }
        throw forbidden();
    }
    private static SearchFailure forbidden() {
        return new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","当前账号没有此违约操作权限");
    }
}
