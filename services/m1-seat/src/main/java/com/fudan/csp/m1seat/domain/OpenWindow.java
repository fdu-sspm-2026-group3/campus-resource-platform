package com.fudan.csp.m1seat.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public record OpenWindow(Instant from, Instant to) {
    public OpenWindow {
        if (from == null || to == null || !from.isBefore(to)) {
            throw new IllegalArgumentException("open window must have from < to");
        }
    }

    public boolean contains(Instant requestedFrom, Instant requestedTo) {
        return !requestedFrom.isBefore(from) && !requestedTo.isAfter(to);
    }

    public static List<OpenWindow> merge(List<OpenWindow> windows) {
        List<OpenWindow> merged = new ArrayList<>();
        for (var window : windows.stream().sorted(Comparator.comparing(OpenWindow::from)).toList()) {
            if (merged.isEmpty() || window.from().isAfter(merged.get(merged.size() - 1).to())) {
                merged.add(window);
                continue;
            }
            int last = merged.size() - 1;
            var previous = merged.get(last);
            if (window.to().isAfter(previous.to())) {
                merged.set(last, new OpenWindow(previous.from(), window.to()));
            }
        }
        return List.copyOf(merged);
    }
}
