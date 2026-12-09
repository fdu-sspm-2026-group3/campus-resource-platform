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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * M1 创建预约（G1-16/17）。
 *
 * <p><b>事务边界是刻意的</b>：所有跨服务读取（D-identity 配置、D-space 主数据与开放时段）
 * 都在事务<b>之外</b>完成，事务内只做三件本地事——取锁、<b>重读本库状态并重新判定</b>、写入。
 * 早先的实现把 HTTP 调用放在事务里并持有教室锁，上游一慢就整间教室排队；
 * 现在锁只覆盖本地读写，判定器在锁内被调用第二次（同一实现，见 R-10）。</p>
 */
@Service
public class ReservationCreationService {
    private final ReservationCreationRepository repository;
    private final SeatSearchRepository stateRepository;
    private final DspaceSearchClient space;
    private final BookingConfigClient config;
    private final Clock clock;
    private final TransactionTemplate writes;
    private final ReservationReminderPlanner reminders;
    private final SeatViolationService violations;
    private final ReservationAuditRepository audit;
    private final BookingTimePolicy time=new BookingTimePolicy();
    private final AvailabilityCalculator availability=new AvailabilityCalculator();

    public ReservationCreationService(ReservationCreationRepository repository,SeatSearchRepository stateRepository,
            DspaceSearchClient space,BookingConfigClient config,Clock clock,PlatformTransactionManager transactions,
            ReservationReminderPlanner reminders,SeatViolationService violations,ReservationAuditRepository audit) {
        this.repository=repository; this.stateRepository=stateRepository; this.space=space; this.config=config; this.clock=clock;
        this.reminders=reminders; this.violations=violations;
        this.audit=audit;
        // READ_COMMITTED ensures a waiter sees the preceding transaction's committed booking after acquiring the lock.
        this.writes=new TransactionTemplate(transactions);
        this.writes.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.writes.setTimeout(30);
    }

    public ReservationCreated reuse(long id, Instant from, String key, Jwt jwt, String trace) {
        long user = bookingUser(jwt);
        validateKey(key);
        var source = repository.reuseSource(id, user)
                .orElseThrow(() -> new SearchFailure(404, "RESOURCE_NOT_FOUND", "历史预约不存在"));
        var command = new ReservationCommand(source.seat(), from, from.plus(source.duration()), id);
        return create(command, key, jwt, trace);
    }

    public ReservationCreated createImmediate(long seatId,int hours,String key,Jwt jwt,String trace) {
        Instant start=clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        return create(new ReservationCommand(seatId,start,start.plus(Duration.ofHours(hours)),null),key,jwt,trace,hours);
    }

    public ReservationCreated create(ReservationCommand q,String key,Jwt jwt,String trace) {
        return create(q,key,jwt,trace,null);
    }

    private ReservationCreated create(ReservationCommand q,String key,Jwt jwt,String trace,Integer immediateHours) {
        long user=bookingUser(jwt),department=positiveIdentity(jwt.getClaims().get("departmentId"));
        validateKey(key);
        String hash=fingerprint(q,immediateHours);

        // ① 事务外快路径：命中回执直接返回首次快照，不触碰任何上游
        var replayed=readOnly().execute(status->repository.receipt(user,key));
        if(replayed.isPresent()) {
            if(!replayed.get().hash().equals(hash)) throw reusedKey();
            return replayed.get().response();
        }

        // ② 事务外完成全部校验与跨服务读取
        if(immediateHours==null && !time.wholeHours(q)) throw new SearchFailure(400,"BOOKING_NOT_ON_HOUR","预约须从整点开始且为整数小时");
        int max=config.positiveInteger("m1.booking.max-hours",jwt,trace);
        if(!time.withinLimit(q,max)) throw new SearchFailure(400,"BOOKING_DURATION_EXCEEDED","预约时长超过当前上限");
        var policy=violations.policy(jwt,trace);
        var suspension=violations.suspension(user,policy);
        if(suspension.isPresent()) {
            var receipt=repository.receipt(user,key);
            if(receipt.isEmpty()) throw SeatViolationService.suspended(suspension.get());
            if(!receipt.get().hash().equals(hash)) throw reusedKey();
            return receipt.get().response();
        }
        int checkin=immediateHours==null ? config.positiveInteger("m1.checkin.window-minutes",jwt,trace) : 15;
        int before=config.positiveInteger("m1.remind.before-minutes",jwt,trace);
        int grace=config.positiveInteger("m1.remind.grace-minutes",jwt,trace);
        if(q.reuseFromReservationId()!=null && !repository.matchesHistory(q.reuseFromReservationId(),user,q))
            throw new SearchFailure(404,"RESOURCE_NOT_FOUND","历史预约不存在或座位、时长不匹配");
        var located=space.seat(q.seatId(),jwt,trace);
        var room=space.room(located.roomId(),jwt,trace);
        if(!room.visibility().equals("CAMPUS") && room.departmentId()!=department) throw forbidden();
        var criteria=new SeatSearchCriteria(room.id(),q.timeFrom(),q.timeTo(),null,null,null);
        var windows=room.active() && located.seat().active() && time.sameOpeningDay(q)
                ?space.windows(criteria,jwt,trace):List.<OpenWindow>of();

        // ③ 事务内：取锁 → 重读本库状态 → 用同一判定器重判 → 写入
        return writes.execute(status->persist(user,key,hash,q,room,located,windows,checkin,before,grace,policy,trace,immediateHours));
    }

    private ReservationCreated persist(long user,String key,String hash,ReservationCommand q,
            DspaceSearchClient.Room room,DspaceSearchClient.LocatedSeat located,List<OpenWindow> windows,
            int checkin,int before,int grace,ViolationBanPolicy policy,String trace,Integer immediateHours) {
        repository.lockRequest(user,key);
        // 并发同键：另一个事务可能已经写入回执
        var receipt=repository.receipt(user,key);
        if(receipt.isPresent()) {
            if(!receipt.get().hash().equals(hash)) throw reusedKey();
            return receipt.get().response();
        }
        // Expiry uses the same user → room lock order, including for bookings in different rooms.
        violations.lockUser(user);
        violations.suspension(user,policy).ifPresent(end->{throw SeatViolationService.suspended(end);});
        // 教室锁只保护本地读写：与 room-blocks 的写入共享同一把锁（7102）
        repository.lockRoom(room.id());
        Instant now=clock.instant();
        if(immediateHours!=null) {
            Instant start=now.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            var actual=new ReservationCommand(q.seatId(),start,start.plus(Duration.ofHours(immediateHours)),null);
            var zone=ZoneId.of("Asia/Shanghai");
            if(!time.sameOpeningDay(actual) || !q.timeFrom().atZone(zone).toLocalDate().equals(start.atZone(zone).toLocalDate()))
                throw new SearchFailure(409,"SEAT_OUT_OF_OPEN_WINDOW","预约时段超出教室开放时间，请重新查询");
            q=actual;
        }
        var criteria=new SeatSearchCriteria(room.id(),q.timeFrom(),q.timeTo(),null,null,null);
        var state=stateRepository.state(criteria);
        var decision=availability.evaluate(new AvailabilityContext(new SeatSnapshot(q.seatId(),located.seat().active()),
                new RoomSnapshot(room.id(),room.active()),q.timeFrom(),q.timeTo(),windows,state.blocks(),
                state.reservations().getOrDefault(q.seatId(),List.of())));
        if(!decision.bookable()) throw new SearchFailure(409,decision.errorCode(),"该时段座位不可预约",decision.details());
        long id=repository.insert(user,room.id(),q,now);
        var result=new ReservationCreated(id,q.seatId(),room.id(),room.name(),located.seat().number(),located.seat().socket(),
                q.timeFrom(),q.timeTo(),"RESERVED",q.timeFrom().plusSeconds(checkin*60L));
        repository.log(user,result,now);
        repository.saveReceipt(user,key,hash,result,now);
        reminders.plan(result,user,before,grace,now);
        audit.enqueue(id,ReservationAuditRepository.Kind.CREATED,null,user,now,trace);
        return result;
    }

    private TransactionTemplate readOnly() {
        var template=new TransactionTemplate(writes.getTransactionManager());
        template.setReadOnly(true);
        return template;
    }

    private static SearchFailure reusedKey() {
        return new SearchFailure(409,"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY","相同请求键不能用于不同预约");
    }

    static long bookingUser(Jwt jwt) {
        Object permissions=jwt.getClaims().get("permissions");
        if(!(permissions instanceof Collection<?> list) || !list.contains("SEAT_BOOK")) throw forbidden();
        return positiveIdentity(jwt.getSubject());
    }

    private static void validateKey(String key) {
        if(key==null || key.isBlank() || key.length()>128) throw new IllegalArgumentException("缺失或非法幂等键");
    }

    private static long positiveIdentity(Object claim) {
        try { long id=Long.parseLong(String.valueOf(claim)); if(id>0) return id; }
        catch(NumberFormatException e) { /* Invalid signed identity claims are not request parameters. */ }
        throw forbidden();
    }

    private static SearchFailure forbidden() {
        return new SearchFailure(403,"FORBIDDEN_MISSING_PERMISSION","身份信息或预约权限不足");
    }

    private static String fingerprint(ReservationCommand q,Integer immediateHours) {
        String value=immediateHours==null ? q.seatId()+"|"+q.timeFrom()+"|"+q.timeTo()+"|"+q.reuseFromReservationId()
                : "immediate|"+q.seatId()+"|"+immediateHours;
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
