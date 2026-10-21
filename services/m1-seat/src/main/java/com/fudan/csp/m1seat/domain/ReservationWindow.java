package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.util.Set;

public record ReservationWindow(String status, Instant from, Instant to) {
    private static final Set<String> ACTIVE_STATUSES = Set.of("RESERVED", "CHECKED_IN");

    public boolean overlapsActive(Instant requestedFrom, Instant requestedTo) {
        return ACTIVE_STATUSES.contains(status)
                && requestedFrom.isBefore(to)
                && requestedTo.isAfter(from);
    }
}
