package com.fudan.csp.m1seat.domain;

import java.util.Comparator;
import java.util.List;

/** Attribute filtering always delegates availability to the existing sole implementation. */
public final class SeatSearchService {
    private final AvailabilityCalculator calculator = new AvailabilityCalculator();
    public List<SeatSearchResult> search(SeatSearchCriteria q, List<SeatSearchCandidate> candidates) {
        return candidates.stream()
                .filter(c -> c.roomId() == q.roomId())
                .filter(c -> q.powerSocketType() == null || c.powerSocketType() == q.powerSocketType())
                .filter(c -> q.floor() == null || c.floor() == q.floor())
                .filter(c -> q.minCapacity() == null || c.roomCapacity() >= q.minCapacity())
                .filter(c -> calculator.evaluate(c.availabilityContext(q.from(), q.to())).bookable())
                .map(SeatSearchResult::from).sorted(Comparator.comparingLong(SeatSearchResult::seatId)).toList();
    }
}
