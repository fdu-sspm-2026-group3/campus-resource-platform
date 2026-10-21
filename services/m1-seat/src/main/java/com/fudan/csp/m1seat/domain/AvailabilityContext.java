package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.util.List;

public record AvailabilityContext(
        SeatSnapshot seat,
        RoomSnapshot room,
        Instant from,
        Instant to,
        List<OpenWindow> openWindows,
        List<RoomBlockWindow> roomBlocks,
        List<ReservationWindow> reservations) {
    public AvailabilityContext {
        if (seat == null || room == null || from == null || to == null || !from.isBefore(to)) {
            throw new IllegalArgumentException("invalid availability context");
        }
        openWindows = List.copyOf(openWindows == null ? List.of() : openWindows);
        roomBlocks = List.copyOf(roomBlocks == null ? List.of() : roomBlocks);
        reservations = List.copyOf(reservations == null ? List.of() : reservations);
    }
}
