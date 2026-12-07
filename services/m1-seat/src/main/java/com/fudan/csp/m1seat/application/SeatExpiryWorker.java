package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.infrastructure.*;
import java.time.Clock;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class SeatExpiryWorker {
    private final SeatExpiryRepository expiry;
    private final CheckinRepository checkins;
    private final ReservationCreationRepository rooms;
    private final SeatViolationRepository violations;
    private final BookingConfigClient config;
    private final Clock clock;
    private final ReservationDeadlineRepository deadlines;
    private final MaintenanceRepository maintenance;
    private final String token;
    private final TransactionTemplate transactions;
    private final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(getClass());
    public SeatExpiryWorker(SeatExpiryRepository expiry,CheckinRepository checkins,ReservationCreationRepository rooms,
            SeatViolationRepository violations,BookingConfigClient config,Clock clock,PlatformTransactionManager manager,
            @Value("${m1.checkin.config-token:}") String token, ReservationDeadlineRepository deadlines,
            MaintenanceRepository maintenance) {
        this.expiry=expiry; this.checkins=checkins; this.rooms=rooms; this.violations=violations;
        this.config=config; this.clock=clock; this.token=token;
        this.deadlines=deadlines;
        this.maintenance=maintenance;
        transactions=new TransactionTemplate(manager); transactions.setTimeout(15);
        transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public void runOnce() {
        Integer minutes=null;
        if (!token.isBlank()) {
            try {minutes=config.positiveInteger("m1.checkin.window-minutes",token,UUID.randomUUID().toString());}
            catch(com.fudan.csp.m1seat.api.SearchFailure e) {log.warn("签到窗口配置不可用，遗留预约延后处理");}
        }
        final Integer legacyMinutes=minutes;
        for(var candidate:expiry.candidates(clock.instant(),legacyMinutes)) {
            if(Thread.currentThread().isInterrupted()) break;
            transactions.executeWithoutResult(s->{
                // 同一教室锁协调创建和释放，预约行锁仲裁签到与超时。
                violations.lockUser(candidate.user());
                rooms.lockRoom(candidate.room());
                var current=checkins.booking(candidate.id());
                if(current.isEmpty() || !current.get().status().equals("RESERVED")) return;
                var b=current.get(); var now=clock.instant();
                if(maintenance.blocked(b)) {
                    maintenance.protectRoom(b.room(),now,null,null);
                    return;
                }
                java.time.Instant deadline;
                try { deadline=deadlines.saved(b).orElseGet(() -> legacyMinutes==null ? null : b.from().plusSeconds(legacyMinutes*60L)); }
                catch(com.fudan.csp.m1seat.api.SearchFailure invalid) { log.warn("预约截止快照无效，延后处理"); return; }
                if(deadline!=null && (!now.isBefore(deadline) || !now.isBefore(b.to()))) expiry.expire(b,now);
            });
        }
    }
}
