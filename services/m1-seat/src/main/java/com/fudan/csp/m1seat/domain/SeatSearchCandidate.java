package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** External master data and local state are snapshots, never shared service entities. */
public record SeatSearchCandidate(long seatId, long roomId, String seatNo,
        int floor, int roomCapacity, PowerSocketType powerSocketType,
        boolean seatActive, boolean roomActive, List<OpenWindow> openWindows,
        List<RoomBlockWindow> roomBlocks, List<ReservationWindow> reservations) {
    public SeatSearchCandidate {
        if (seatId < 1 || roomId < 1 || seatNo == null || seatNo.isBlank()
                || floor < 1 || roomCapacity < 1) throw new IllegalArgumentException("invalid candidate");
        Objects.requireNonNull(powerSocketType);
        // Unknown state must not silently become an empty set of conflicts.
        openWindows = List.copyOf(openWindows);
        roomBlocks = List.copyOf(roomBlocks);
        reservations = List.copyOf(reservations);
    }
    AvailabilityContext availabilityContext(Instant from, Instant to) {
        return new AvailabilityContext(new SeatSnapshot(seatId, seatActive),
                new RoomSnapshot(roomId, roomActive), from, to, openWindows, roomBlocks, reservations);
    }
}
