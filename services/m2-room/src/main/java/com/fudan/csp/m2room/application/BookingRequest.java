package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Set;

public record BookingRequest(long roomId, LocalDate date, Instant from, Instant to,
        String purpose, int expectedAttendees, String contactPhone) {
    private static final Set<String> FIELDS = Set.of("roomId", "date", "timeFrom", "timeTo",
            "purpose", "expectedAttendees", "contactPhone");
    private static final ZoneId CAMPUS = ZoneId.of("Asia/Shanghai");

    public static BookingRequest parse(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != FIELDS.size()) throw BookingFailure.invalid();
        body.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) throw BookingFailure.invalid();
        });
        for (String field : FIELDS) if (!body.hasNonNull(field)) throw BookingFailure.invalid();
        try {
            long room = positiveLong(body.get("roomId"));
            JsonNode attendees = body.get("expectedAttendees");
            if (!attendees.canConvertToInt()) throw BookingFailure.invalid();
            int count = Math.toIntExact(positiveLong(attendees));
            LocalDate date = LocalDate.parse(text(body, "date"));
            Instant from = OffsetDateTime.parse(text(body, "timeFrom")).toInstant();
            Instant to = OffsetDateTime.parse(text(body, "timeTo")).toInstant();
            requireWindow(from, to);
            if (!date.equals(from.atZone(CAMPUS).toLocalDate())) throw BookingFailure.invalid();
            return new BookingRequest(room, date, from, to, text(body, "purpose").strip(), count,
                    text(body, "contactPhone").strip());
        } catch (java.time.DateTimeException | ArithmeticException invalid) {
            throw BookingFailure.invalid();
        }
    }

    public void requireDuration(int maxMinutes) {
        if (Duration.between(from, to).compareTo(Duration.ofMinutes(maxMinutes)) > 0) throw BookingFailure.invalid();
    }

    public static void requireWindow(Instant from, Instant to) {
        if (from == null || to == null || !from.isBefore(to) || !wholeHour(from) || !wholeHour(to))
            throw BookingFailure.invalid();
    }

    private static boolean wholeHour(Instant instant) {
        var time = instant.atZone(CAMPUS);
        return time.getMinute() == 0 && time.getSecond() == 0 && time.getNano() == 0;
    }

    private static long positiveLong(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) {
            throw BookingFailure.invalid();
        }
        return value.longValue();
    }

    private static String text(JsonNode body, String key) {
        JsonNode value = body.get(key);
        if (!value.isTextual() || value.textValue().isBlank()) throw BookingFailure.invalid();
        return value.textValue();
    }
}
