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
    private final String token;
    private final TransactionTemplate transactions;
    private final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(getClass());
    public SeatExpiryWorker(SeatExpiryRepository expiry,CheckinRepository checkins,ReservationCreationRepository rooms,
            SeatViolationRepository violations,BookingConfigClient config,Clock clock,PlatformTransactionManager manager,
            @Value("${m1.checkin.config-token:}") String token) {
        this.expiry=expiry; this.checkins=checkins; this.rooms=rooms; this.violations=violations;
        this.config=config; this.clock=clock; this.token=token;
        transactions=new TransactionTemplate(manager); transactions.setTimeout(15);
        transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public void runOnce() {
        if(token.isBlank()) return;
        int minutes;
        try {minutes=config.positiveInteger("m1.checkin.window-minutes",token,UUID.randomUUID().toString());}
        catch(com.fudan.csp.m1seat.api.SearchFailure e) {log.warn("签到窗口配置不可用，延后超时处理"); return;}
        for(var candidate:expiry.candidates(clock.instant(),minutes)) {
            if(Thread.currentThread().isInterrupted()) break;
            transactions.executeWithoutResult(s->{
                // Same room lock as creation/release; row lock arbitrates against check-in.
                violations.lockUser(candidate.user());
                rooms.lockRoom(candidate.room());
                var current=checkins.booking(candidate.id());
                if(current.isEmpty() || !current.get().status().equals("RESERVED")) return;
                var b=current.get(); var now=clock.instant();
                if(!now.isBefore(b.from().plusSeconds(minutes*60L)) || !now.isBefore(b.to())) expiry.expire(b,now);
            });
        }
    }
}
