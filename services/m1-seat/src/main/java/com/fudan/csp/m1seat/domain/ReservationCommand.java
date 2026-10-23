package com.fudan.csp.m1seat.domain;

import java.time.Instant;

public record ReservationCommand(long seatId,Instant timeFrom,Instant timeTo,Long reuseFromReservationId) {
    public ReservationCommand {
        if(seatId<1 || timeFrom==null || timeTo==null || !timeFrom.isBefore(timeTo)
                || (reuseFromReservationId!=null && reuseFromReservationId<1))
            throw new IllegalArgumentException("非法预约参数");
    }
}
