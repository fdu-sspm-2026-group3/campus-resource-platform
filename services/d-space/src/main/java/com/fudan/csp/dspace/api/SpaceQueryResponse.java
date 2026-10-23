package com.fudan.csp.dspace.api;

import com.fudan.csp.dspace.domain.SpaceData;

public final class SpaceQueryResponse {
    private SpaceQueryResponse() {}
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record Room(long roomId, String name, String location, long departmentId, int capacity,
            boolean active, Integer floor, String visibility) {
        public static Room from(SpaceData.Room r) {
            return new Room(r.id(), r.name(), r.location(), r.departmentId(), r.capacity(), r.active(), r.floor(), r.visibility());
        }
    }
    public record Seat(long seatId, long roomId, String seatNo, SpaceData.PowerSocketType powerSocketType, boolean active) {
        public static Seat from(SpaceData.Seat s) {
            return new Seat(s.id(), s.roomId(), s.seatNo(), s.powerSocketType(), s.active());
        }
    }
}
