package com.fudan.csp.m1seat.domain;

import java.time.Instant;

public record RoomBlockWindow(String source, String sourceRef, Instant from, Instant to) {
    public boolean overlaps(Instant requestedFrom, Instant requestedTo) {
        return (to == null || requestedFrom.isBefore(to))
                && (from == null || requestedTo.isAfter(from));
    }
}
