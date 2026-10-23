package com.fudan.csp.m1seat.domain;

import java.time.*;

public final class BookingTimePolicy {
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    public boolean wholeHours(ReservationCommand q) {
        var start=q.timeFrom().atZone(ZONE);
        Duration duration=Duration.between(q.timeFrom(),q.timeTo());
        return start.getMinute()==0 && start.getSecond()==0 && start.getNano()==0
                && duration.getNano()==0 && duration.getSeconds()%3600==0;
    }
    public boolean withinLimit(ReservationCommand q,int maxHours) {
        return Duration.between(q.timeFrom(),q.timeTo()).compareTo(Duration.ofHours(maxHours))<=0;
    }
    public boolean sameOpeningDay(ReservationCommand q) {
        return q.timeFrom().atZone(ZONE).toLocalDate().equals(q.timeTo().minusNanos(1).atZone(ZONE).toLocalDate());
    }
}
