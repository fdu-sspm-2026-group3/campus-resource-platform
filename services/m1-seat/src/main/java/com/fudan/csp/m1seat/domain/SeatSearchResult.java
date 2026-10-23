package com.fudan.csp.m1seat.domain;

/** Public value projection; no reservation ownership or internal conflict data. */
public record SeatSearchResult(long seatId, long roomId, String seatNo,
        int floor, int roomCapacity, PowerSocketType powerSocketType) {
    static SeatSearchResult from(SeatSearchCandidate c) {
        return new SeatSearchResult(c.seatId(), c.roomId(), c.seatNo(),
                c.floor(), c.roomCapacity(), c.powerSocketType());
    }
}
