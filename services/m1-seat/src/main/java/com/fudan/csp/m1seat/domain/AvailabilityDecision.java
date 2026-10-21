package com.fudan.csp.m1seat.domain;

import java.util.Map;

public record AvailabilityDecision(boolean bookable, String errorCode, Map<String, Object> details) {
    public AvailabilityDecision {
        details = Map.copyOf(details == null ? Map.of() : details);
    }

    public static AvailabilityDecision available() {
        return new AvailabilityDecision(true, null, Map.of());
    }

    public static AvailabilityDecision rejected(String code) {
        return rejected(code, Map.of());
    }

    public static AvailabilityDecision rejected(String code, Map<String, Object> details) {
        return new AvailabilityDecision(false, code, details);
    }
}
