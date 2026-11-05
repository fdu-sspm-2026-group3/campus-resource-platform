package com.fudan.csp.m1seat.domain;

import java.util.List;

public record RoomAvailabilityDecision(List<String> constraints,List<RoomBlockWindow> blocks,List<Long> occupiedSeatIds) {
    public boolean bookable() { return constraints.isEmpty() && blocks.isEmpty() && occupiedSeatIds.isEmpty(); }
}
