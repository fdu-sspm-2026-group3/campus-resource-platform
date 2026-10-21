package com.fudan.csp.m1seat.domain;

import java.time.Instant;

public record OpenWindow(Instant from, Instant to) {
    public OpenWindow {
        if (from == null || to == null || !from.isBefore(to)) {
            throw new IllegalArgumentException("open window must have from < to");
        }
    }

    public boolean contains(Instant requestedFrom, Instant requestedTo) {
        return !requestedFrom.isBefore(from) && !requestedTo.isAfter(to);
    }
}
