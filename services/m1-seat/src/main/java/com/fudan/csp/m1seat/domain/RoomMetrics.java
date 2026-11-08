package com.fudan.csp.m1seat.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record RoomMetrics(long roomId, double openSeatHours, double reservedSeatHours,
                          @JsonInclude(JsonInclude.Include.ALWAYS) Double utilizationRate,
                          long completedReservations, int activeSeatCount,
                          @JsonInclude(JsonInclude.Include.ALWAYS) Double turnoverRate,
                          long violationCount, List<PeakHour> peakHours) {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public record PeakHour(int hour, double reservedSeatHours) {}
    public record SeatSpan(long seat, OpenWindow interval) {}

    public static RoomMetrics calculate(long room, Set<Long> seats, List<OpenWindow> openWindows,
                                        List<SeatSpan> reservations, long completed, long violations) {
        Duration openTime = Duration.ZERO;
        for (var window : openWindows) {
            openTime = openTime.plus(Duration.between(window.from(), window.to()));
        }
        int activeCount = openTime.isZero() ? 0 : seats.size();
        double openHours = hours(openTime.multipliedBy(activeCount));

        Map<Long, List<OpenWindow>> bySeat = new HashMap<>();
        for (var reservation : reservations) {
            if (seats.contains(reservation.seat())) {
                bySeat.computeIfAbsent(reservation.seat(), id -> new ArrayList<>()).add(reservation.interval());
            }
        }
        Duration[] bins = new Duration[24];
        Arrays.fill(bins, Duration.ZERO);
        for (var intervals : bySeat.values()) {
            addIntersections(OpenWindow.merge(intervals), openWindows, bins);
        }

        List<PeakHour> peaks = new ArrayList<>();
        Duration total = Duration.ZERO;
        for (int hour = 0; hour < bins.length; hour++) {
            if (!bins[hour].isZero()) {
                total = total.plus(bins[hour]);
                peaks.add(new PeakHour(hour, hours(bins[hour])));
            }
        }
        double reservedHours = hours(total);
        return new RoomMetrics(room, openHours, reservedHours, openHours == 0 ? null : reservedHours / openHours,
                completed, activeCount, activeCount == 0 ? null : (double) completed / activeCount,
                violations, List.copyOf(peaks));
    }

    private static void addIntersections(List<OpenWindow> occupied, List<OpenWindow> open, Duration[] bins) {
        int booking = 0;
        int window = 0;
        while (booking < occupied.size() && window < open.size()) {
            var a = occupied.get(booking);
            var b = open.get(window);
            Instant from = a.from().isAfter(b.from()) ? a.from() : b.from();
            Instant to = a.to().isBefore(b.to()) ? a.to() : b.to();
            addHours(from, to, bins);
            if (a.to().isBefore(b.to())) {
                booking++;
            } else {
                window++;
            }
        }
    }

    private static void addHours(Instant from, Instant to, Duration[] bins) {
        while (from.isBefore(to)) {
            var local = from.atZone(ZONE);
            Instant nextHour = local.truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant();
            Instant end = nextHour.isBefore(to) ? nextHour : to;
            int hour = local.getHour();
            bins[hour] = bins[hour].plus(Duration.between(from, end));
            from = end;
        }
    }

    private static double hours(Duration time) {
        return (time.getSeconds() + time.getNano() / 1_000_000_000d) / 3600;
    }
}
