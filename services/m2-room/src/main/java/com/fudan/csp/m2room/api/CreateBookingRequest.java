package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.SubmissionCommand;
import com.fudan.csp.m2room.application.SubmissionInputException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Set;

/** 对外 DTO 独立于持久化；显式检查 JSON 类型，禁止静默丢弃代填身份或审批人的字段。 */
public record CreateBookingRequest(long roomId, LocalDate date, OffsetDateTime timeFrom,
        OffsetDateTime timeTo, String purpose, int expectedAttendees, String contactPhone) {
    private static final Set<String> FIELDS = Set.of("roomId", "date", "timeFrom", "timeTo",
            "purpose", "expectedAttendees", "contactPhone");

    public static CreateBookingRequest parse(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != FIELDS.size()) throw new SubmissionInputException();
        body.fieldNames().forEachRemaining(name -> {
            if (!FIELDS.contains(name)) throw new SubmissionInputException();
        });
        JsonNode room = body.path("roomId"), attendees = body.path("expectedAttendees");
        if (!room.isIntegralNumber() || !room.canConvertToLong() || room.longValue() <= 0
                || !attendees.isIntegralNumber() || !attendees.canConvertToInt() || attendees.intValue() <= 0) {
            throw new SubmissionInputException();
        }
        try {
            String date = text(body, "date"), from = text(body, "timeFrom"), to = text(body, "timeTo");
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                    || !from.matches("[0-9]{4}-.*") || !to.matches("[0-9]{4}-.*")) throw new SubmissionInputException();
            return new CreateBookingRequest(room.longValue(), LocalDate.parse(date), OffsetDateTime.parse(from),
                    OffsetDateTime.parse(to), text(body, "purpose"), attendees.intValue(), text(body, "contactPhone"));
        } catch (DateTimeException invalid) {
            throw new SubmissionInputException();
        }
    }

    private static String text(JsonNode body, String name) {
        if (!body.path(name).isTextual()) throw new SubmissionInputException();
        return body.path(name).textValue();
    }

    public SubmissionCommand command(long authenticatedApplicant, String key) {
        return new SubmissionCommand(authenticatedApplicant, key, roomId, date, timeFrom, timeTo,
                purpose, expectedAttendees, contactPhone);
    }

    @Override
    public String toString() { return "CreateBookingRequest[redacted]"; }
}
