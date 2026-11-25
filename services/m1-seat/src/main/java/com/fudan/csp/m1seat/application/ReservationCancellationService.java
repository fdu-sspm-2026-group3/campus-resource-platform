package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.ReservationCreated;
import com.fudan.csp.m1seat.infrastructure.*;
import java.time.Clock;
import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReservationCancellationService {
    private final ReservationCancellationRepository repository;
    private final CheckinRepository bookings;
    private final ReservationCreationRepository rooms;
    private final ReservationReminderRepository reminders;
    private final DspaceSearchClient space;
    private final BookingConfigClient config;
    private final Clock clock;
    private final ReservationAuditRepository audit;
    private final TransactionTemplate transactions;
    public ReservationCancellationService(ReservationCancellationRepository repository,CheckinRepository bookings,
            ReservationCreationRepository rooms,ReservationReminderRepository reminders,DspaceSearchClient space,BookingConfigClient config,
            Clock clock,PlatformTransactionManager manager,ReservationAuditRepository audit) {
        this.repository=repository; this.bookings=bookings; this.rooms=rooms; this.reminders=reminders; this.space=space; this.config=config; this.clock=clock;
        this.audit=audit;
        transactions=new TransactionTemplate(manager); transactions.setTimeout(20);
        transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public ReservationCreated cancel(long id,String key,Jwt jwt,String trace) {
        Object permissions=jwt.getClaims().get("permissions"); long user;
        try {user=Long.parseLong(jwt.getSubject()); if(user<1) throw new NumberFormatException();}
        catch(NumberFormatException e) {throw fail(403,"FORBIDDEN_MISSING_PERMISSION");}
        if(!(permissions instanceof Collection<?> p) || !p.contains("SEAT_BOOK")) throw fail(403,"FORBIDDEN_MISSING_PERMISSION");
        if(id<1 || key==null || key.isBlank() || key.length()>128) throw new IllegalArgumentException();
        var receipt=repository.receipt(user,key);
        if(receipt.isPresent()) return replay(receipt.get(),id);
        var preview=repository.preview(id,user).orElseThrow(()->fail(404,"RESOURCE_NOT_FOUND"));
        if(!List.of("RESERVED","CHECKED_IN","CANCELLED").contains(preview.status())) throw fail(409,"CONFLICT");
        // Legacy metadata is fetched before taking any business lock; normal bookings use the durable creation snapshot.
        var snapshot=repository.snapshot(id,user).orElseGet(()->{
            var seat=space.seat(preview.seat(),jwt,trace); var room=space.room(preview.room(),jwt,trace);
            if(seat.roomId()!=preview.room()) throw SearchFailure.upstream();
            int window=config.positiveInteger("m1.checkin.window-minutes",jwt,trace);
            return new ReservationCreated(id,preview.seat(),preview.room(),room.name(),seat.seat().number(),seat.seat().socket(),
                    preview.from(),preview.to(),"RESERVED",preview.from().plusSeconds(window*60L));
        });
        return transactions.execute(s->{
            repository.lock(user,key); var existing=repository.receipt(user,key);
            if(existing.isPresent()) return replay(existing.get(),id);
            rooms.lockRoom(preview.room());
            var b=bookings.booking(id).filter(v->v.user()==user).orElseThrow(()->fail(404,"RESOURCE_NOT_FOUND"));
            if(!List.of("RESERVED","CHECKED_IN","CANCELLED").contains(b.status())) throw fail(409,"CONFLICT");
            if(!b.status().equals("CANCELLED")) {
                var now=clock.instant(); repository.cancel(b,now); reminders.stop(id,now);
                audit.enqueue(id,ReservationAuditRepository.Kind.CANCELLED,b.status(),user,now,trace);
            }
            var response=new ReservationCreated(id,snapshot.seatId(),snapshot.roomId(),snapshot.roomName(),snapshot.seatNo(),snapshot.powerSocketType(),
                    snapshot.timeFrom(),snapshot.timeTo(),"CANCELLED",snapshot.checkinDeadline());
            repository.save(user,key,id,response); return response;
        });
    }
    private ReservationCreated replay(ReservationCancellationRepository.Receipt receipt,long id) {
        if(receipt.reservation()!=id) throw fail(409,"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"); return receipt.response();
    }
    private static SearchFailure fail(int status,String code) {return new SearchFailure(status,code,"预约不存在、权限不足或状态不允许取消");}
}
