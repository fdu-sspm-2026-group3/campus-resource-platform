package com.fudan.csp.dspace.domain;

public final class SpaceData {
    private SpaceData() {}
    public enum PowerSocketType { FIXED, RAIL, NONE }
    public record Room(long id, String name, String location, long departmentId, int capacity,
            boolean active, Integer floor, String visibility) {}
    public record Seat(long id, long roomId, String seatNo, PowerSocketType powerSocketType, boolean active) {}
    public static class Missing extends RuntimeException {
        public Missing(String resource) { super(resource + "不存在或已注销"); }
    }
}
