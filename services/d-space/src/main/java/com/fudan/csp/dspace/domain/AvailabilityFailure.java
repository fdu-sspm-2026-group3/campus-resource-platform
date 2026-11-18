package com.fudan.csp.dspace.domain;

public final class AvailabilityFailure {
    private AvailabilityFailure() {}
    public static class Invalid extends RuntimeException {}
    public static class InvalidActor extends RuntimeException {}
    public static class KeyConflict extends RuntimeException {}
}
