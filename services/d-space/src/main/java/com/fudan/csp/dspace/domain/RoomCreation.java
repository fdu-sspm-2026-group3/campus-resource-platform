package com.fudan.csp.dspace.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

public record RoomCreation(String name, String location, long departmentId, int capacity,
        Integer floor, String visibility, List<Weekly> weekly, List<ExceptionDay> exceptions) {
    public record Window(int from, int to) {}
    public record Weekly(int day, List<Window> windows) {}
    public record ExceptionDay(LocalDate date, String reason, List<Window> windows) {}

    public static RoomCreation parse(JsonNode body) {
        require(body.isObject());
        var allowed = Set.of("name", "location", "departmentId", "capacity", "floor", "visibility",
                "weeklyOpenWindows", "openWindowExceptions");
        body.fieldNames().forEachRemaining(field -> require(allowed.contains(field)));
        String name = text(body.path("name"), 100), location = text(body.path("location"), 255);
        JsonNode department = body.path("departmentId");
        require(department.isIntegralNumber() && department.canConvertToLong() && department.longValue() > 0);
        int capacity = positiveInt(body.path("capacity"));
        Integer floor = body.path("floor").isMissingNode() || body.path("floor").isNull()
                ? null : positiveInt(body.path("floor"));
        String visibility = body.has("visibility") ? text(body.get("visibility"), 10) : "DEPARTMENT";
        require(Set.of("CAMPUS", "DEPARTMENT").contains(visibility));
        List<Weekly> weekly = new ArrayList<>();
        Set<Integer> days = new HashSet<>();
        for (JsonNode rule : array(body, "weeklyOpenWindows")) {
            require(rule.isObject());
            int day = positiveInt(rule.path("dayOfWeek"));
            require(day <= 7 && days.add(day));
            weekly.add(new Weekly(day, windows(rule.path("windows"))));
        }
        List<ExceptionDay> exceptions = new ArrayList<>();
        Set<LocalDate> dates = new HashSet<>();
        for (JsonNode rule : array(body, "openWindowExceptions")) {
            require(rule.isObject());
            String raw = text(rule.path("date"), 10);
            require(raw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
            LocalDate date;
            try { date = LocalDate.parse(raw); }
            catch (DateTimeParseException e) { throw new AvailabilityFailure.Invalid(); }
            require(dates.add(date));
            exceptions.add(new ExceptionDay(date, text(rule.path("reason"), Integer.MAX_VALUE),
                    windows(rule.path("windows"))));
        }
        return new RoomCreation(name, location, department.longValue(), capacity, floor, visibility,
                List.copyOf(weekly), List.copyOf(exceptions));
    }

    private static Iterable<JsonNode> array(JsonNode body, String field) {
        if (!body.has(field)) return List.of();
        require(body.get(field).isArray());
        return body.get(field);
    }

    private static List<Window> windows(JsonNode value) {
        require(value.isArray());
        List<Window> result = new ArrayList<>();
        int previousEnd = 0;
        for (JsonNode window : value) {
            require(window.isObject());
            int from = minute(window.path("from"), false), to = minute(window.path("to"), true);
            require(from < to && from >= previousEnd);
            result.add(new Window(from, to)); previousEnd = to;
        }
        return List.copyOf(result);
    }

    private static int minute(JsonNode value, boolean end) {
        require(value.isTextual());
        String raw = value.textValue();
        if (end && raw.equals("24:00")) return 1440;
        require(raw.matches("([01][0-9]|2[0-3]):[0-5][0-9]"));
        return Integer.parseInt(raw.substring(0, 2)) * 60 + Integer.parseInt(raw.substring(3));
    }

    private static int positiveInt(JsonNode value) {
        require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0);
        return value.intValue();
    }

    private static String text(JsonNode value, int max) {
        require(value.isTextual());
        String text = value.textValue();
        require(!text.isBlank() && text.codePointCount(0, text.length()) <= max);
        return text;
    }

    private static void require(boolean valid) {
        if (!valid) throw new AvailabilityFailure.Invalid();
    }
}
