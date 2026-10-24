package com.fudan.csp.m1seat.domain;

import java.util.List;

public record RoomAvailabilityResult(long roomId,boolean bookable,List<Conflict> conflicts,int totalSeats,int occupiedSeats) {
    public record Conflict(String type,Integer count,List<String> sampleSeatNos,String source,String sourceRef) {
        public static Conflict constraint(String type) { return new Conflict(type,null,null,null,null); }
    }
}
