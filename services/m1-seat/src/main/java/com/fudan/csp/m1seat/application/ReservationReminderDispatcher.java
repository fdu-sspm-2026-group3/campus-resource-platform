package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.infrastructure.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ReservationReminderDispatcher {
    private final ReservationReminderRepository repository;
    private final CheckinRepository bookings;
    private final ReminderNotifyClient notify;
    private final BookingConfigClient config;
    private final String configToken;
    private final Clock clock;
    private final ReservationDeadlineRepository deadlines;
    private final TransactionTemplate transactions;
    public ReservationReminderDispatcher(ReservationReminderRepository repository,CheckinRepository bookings,ReminderNotifyClient notify,
            BookingConfigClient config,Clock clock,PlatformTransactionManager manager,@Value("${m1.checkin.config-token:}") String configToken,
            ReservationDeadlineRepository deadlines) {
        this.repository=repository; this.bookings=bookings; this.notify=notify; this.config=config; this.clock=clock; this.configToken=configToken;
        this.deadlines=deadlines;
        transactions=new TransactionTemplate(manager); transactions.setTimeout(45);
        transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public void runOnce() {
        if(!notify.enabled()) return;
        // 先持久化发送意图，后续事务重查预约再外发或对账。
        for(int pass=0;pass<2;pass++) for(var candidate:repository.candidates(clock.instant())) {
            if(Thread.currentThread().isInterrupted()) return;
            transactions.executeWithoutResult(s->{
                var booking=bookings.booking(candidate.reservation());
                if(booking.isEmpty()) return;
                var task=repository.lock(candidate.id());
                if(!List.of("PENDING","CANCEL_PENDING","ACCEPTED").contains(task.state())) return;
                try {process(task,booking.get());}
                catch(org.springframework.web.client.RestClientException|IllegalArgumentException|com.fudan.csp.m1seat.api.SearchFailure e) {
                    repository.retry(task.id(),clock.instant(),task.state());
                }
            });
        }
    }
    private void process(ReservationReminderRepository.Task task,CheckinRepository.Booking b) {
        Instant now=clock.instant();
        boolean valid=b.status().equals("RESERVED") && !task.state().equals("CANCEL_PENDING");
        if(task.kind().equals("BEFORE")) valid=valid && now.isBefore(b.from());
        else if(valid) {
            if(now.isBefore(task.sendAt())) return;
            var deadline=deadlines.saved(b);
            if(deadline.isEmpty()) {
                if(configToken.isBlank()) {repository.retry(task.id(),now,task.state()); return;}
                int window=config.positiveInteger("m1.checkin.window-minutes",configToken,UUID.randomUUID().toString());
                deadline=Optional.of(b.from().plusSeconds(window*60L));
            }
            valid=now.isBefore(deadline.get()) && now.isBefore(b.to());
        }
        if(!valid) {stop(task); return;}
        if(task.state().equals("ACCEPTED")) return;
        if(!task.started()) {repository.start(task.id()); return;}
        var remote=notify.post(task.payload()); repository.state(task.id(),"ACCEPTED",remote.id());
    }
    private void stop(ReservationReminderRepository.Task task) {
        if(!task.started()) {repository.state(task.id(),"SUPPRESSED",null); return;}
        String key=notify.key(task.payload()),id=task.messageId();
        if(id==null) {
            var remote=notify.find(key);
            if(remote.isEmpty()) {repository.retry(task.id(),clock.instant(),"CANCEL_PENDING"); return;}
            id=remote.get().id(); repository.state(task.id(),"CANCEL_PENDING",id);
        }
        var result=notify.cancel(id,key);
        if(result.status().equals("CANCELLED")) repository.state(task.id(),"CANCELLED",id);
        else if(result.status().equals("SENT")) repository.state(task.id(),"COMPLETED",id);
        else repository.retry(task.id(),clock.instant(),"CANCEL_PENDING");
    }
}
