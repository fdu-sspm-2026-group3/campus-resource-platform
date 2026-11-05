package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

/** The single M1 implementation of the REQ-M1-004 availability formula. */
public final class AvailabilityCalculator {

    public AvailabilityDecision evaluate(AvailabilityContext context) {
        if (!masterAvailable(context.seat().active(),context.room())) {
            return AvailabilityDecision.rejected("SEAT_NOT_AVAILABLE");
        }

        if (!insideOpenWindow(context.openWindows(),context.from(),context.to())) {
            return AvailabilityDecision.rejected("SEAT_OUT_OF_OPEN_WINDOW");
        }

        return evaluateOccupancy(context);
    }

    /** Release reports remaining occupancy only; it does not assert master-data or opening-hours eligibility. */
    public AvailabilityDecision evaluateOccupancy(AvailabilityContext context) {
        return overlappingBlocks(context.roomBlocks(),context.from(),context.to())
                .findFirst()
                .map(block -> AvailabilityDecision.rejected(
                        "SEAT_BLOCKED_BY_ROOM",
                        Map.of("blockSource", block.source(), "sourceRef", block.sourceRef())))
                .orElseGet(() -> occupied(context.reservations(),context.from(),context.to())
                        ? AvailabilityDecision.rejected("SEAT_ALREADY_TAKEN")
                        : AvailabilityDecision.available());
    }

    /** A whole-room preflight needs every conflict, including bookings whose master seat was later retired. */
    public RoomAvailabilityDecision evaluateRoom(RoomAvailabilityContext context) {
        List<String> constraints=new ArrayList<>();
        if(!masterAvailable(context.activeSeats()>0,context.room())) constraints.add("UNAVAILABLE_MASTER");
        if(!insideOpenWindow(context.openWindows(),context.from(),context.to())) constraints.add("OUT_OF_OPEN_WINDOW");
        var blocks=overlappingBlocks(context.roomBlocks(),context.from(),context.to())
                .sorted(Comparator.comparing(RoomBlockWindow::source).thenComparing(RoomBlockWindow::sourceRef)).toList();
        var occupiedSeats=context.reservations().entrySet().stream()
                .filter(e->occupied(e.getValue(),context.from(),context.to())).map(Map.Entry::getKey).sorted().toList();
        return new RoomAvailabilityDecision(List.copyOf(constraints),blocks,occupiedSeats);
    }
    private static boolean masterAvailable(boolean seatActive,RoomSnapshot room) { return seatActive && room.active(); }
    private static boolean insideOpenWindow(List<OpenWindow> windows,Instant from,Instant to) {
        return windows.stream().anyMatch(window->window.contains(from,to));
    }
    private static Stream<RoomBlockWindow> overlappingBlocks(List<RoomBlockWindow> blocks,Instant from,Instant to) {
        return blocks.stream().filter(block->block.overlaps(from,to));
    }
    private static boolean occupied(List<ReservationWindow> reservations,Instant from,Instant to) {
        return reservations.stream().anyMatch(reservation->reservation.overlapsActive(from,to));
    }
}
