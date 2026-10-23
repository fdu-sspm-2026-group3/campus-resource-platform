package com.fudan.csp.m1seat.domain;

import java.time.Instant;

/** Public value snapshot, deliberately separate from the persistence model. */
public record ReservationCreated(long reservationId,long seatId,long roomId,String roomName,String seatNo,
        PowerSocketType powerSocketType,Instant timeFrom,Instant timeTo,String status,Instant checkinDeadline) {}
