package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

public record ViolationBanPolicy(int limit,int days) {
    public record Event(long id,Instant occurredAt) {}
    public record Restriction(long triggerViolationId,Instant suspendedUntil) {}
    /** 违约按发生时间和编号升序排列，且发生时间不晚于当前时间。 */
    public Optional<Restriction> restriction(Iterable<Event> events,Instant now) {
        int count=0;
        Restriction current=null;
        for(Event event:events) {
            var occurred=event.occurredAt();
            if(current!=null && occurred.isBefore(current.suspendedUntil())) continue;
            if(++count==limit) {
                current=new Restriction(event.id(),occurred.plus(days,ChronoUnit.DAYS));
                count=0;
            }
        }
        return Optional.ofNullable(current).filter(item->now.isBefore(item.suspendedUntil()));
    }
}
