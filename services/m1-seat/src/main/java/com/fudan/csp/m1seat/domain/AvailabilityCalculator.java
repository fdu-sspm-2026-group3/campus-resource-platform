package com.fudan.csp.m1seat.domain;

import java.util.Map;

/** The single M1 implementation of the REQ-M1-004 availability formula. */
public final class AvailabilityCalculator {

    public AvailabilityDecision evaluate(AvailabilityContext context) {
        if (!context.seat().active() || !context.room().active()) {
            return AvailabilityDecision.rejected("SEAT_NOT_AVAILABLE");
        }

        boolean insideOpenWindow = context.openWindows().stream()
                .anyMatch(window -> window.contains(context.from(), context.to()));
        if (!insideOpenWindow) {
            return AvailabilityDecision.rejected("SEAT_OUT_OF_OPEN_WINDOW");
        }

        return evaluateOccupancy(context);
    }

    /** Release reports remaining occupancy only; it does not assert master-data or opening-hours eligibility. */
    public AvailabilityDecision evaluateOccupancy(AvailabilityContext context) {
        return context.roomBlocks().stream()
                .filter(block -> block.overlaps(context.from(), context.to()))
                .findFirst()
                .map(block -> AvailabilityDecision.rejected(
                        "SEAT_BLOCKED_BY_ROOM",
                        Map.of("blockSource", block.source(), "sourceRef", block.sourceRef())))
                .orElseGet(() -> context.reservations().stream()
                        .anyMatch(reservation -> reservation.overlapsActive(context.from(), context.to()))
                        ? AvailabilityDecision.rejected("SEAT_ALREADY_TAKEN")
                        : AvailabilityDecision.available());
    }
}
