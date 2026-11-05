package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.util.*;

public record RoomAvailabilityContext(RoomSnapshot room,int activeSeats,Instant from,Instant to,
        List<OpenWindow> openWindows,List<RoomBlockWindow> roomBlocks,Map<Long,List<ReservationWindow>> reservations) {
    public RoomAvailabilityContext {
        if(room==null || activeSeats<0 || from==null || to==null || !from.isBefore(to))
            throw new IllegalArgumentException("invalid room availability context");
        openWindows=List.copyOf(openWindows); roomBlocks=List.copyOf(roomBlocks); reservations=Map.copyOf(reservations);
    }
}
