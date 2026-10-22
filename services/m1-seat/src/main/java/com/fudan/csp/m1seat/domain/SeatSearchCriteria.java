package com.fudan.csp.m1seat.domain;

import java.time.Instant;

public record SeatSearchCriteria(long roomId, Instant from, Instant to,
        PowerSocketType powerSocketType, Integer floor, Integer minCapacity) {
    public SeatSearchCriteria {
        if (roomId < 1 || from == null || to == null || !from.isBefore(to)
                || (floor != null && floor < 1) || (minCapacity != null && minCapacity < 1)) {
            throw new IllegalArgumentException("invalid search criteria");
        }
    }
}
