package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

public record ViolationBanPolicy(int limit,int days) {
    /** Events are in ascending (occurredAt, id) order and no later than now. */
    public Optional<Instant> suspendedUntil(Iterable<Instant> events,Instant now) {
        int count=0;
        Instant end=null;
        for(Instant occurred:events) {
            if(end!=null && occurred.isBefore(end)) continue;
            if(++count==limit) {
                end=occurred.plus(days,ChronoUnit.DAYS);
                count=0;
            }
        }
        return Optional.ofNullable(end).filter(now::isBefore);
    }
}
