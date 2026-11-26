package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import com.fudan.csp.m2room.application.BookingWritebackDispatcher;
import static org.assertj.core.api.Assertions.assertThat;

/** Captures actual Spring HTTP bodies; fixture users and times are explicitly synthetic. */
class ResponseSchemaEvidenceTest extends CompleteWorkflowFixture {
    @Autowired BookingWritebackDispatcher writebacks;
    final List<Map<String, Object>> cases = new ArrayList<>();

    JsonNode capture(String version, String path, String template, HttpMethod method, long actor,
            Object body, int expected) throws Exception {
        var headers = new HttpHeaders(); headers.setBearerAuth(token(actor)); headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "schema-" + cases.size());
        headers.set("X-Request-Id", UUID.randomUUID().toString());
        var response = http.exchange("/api/m2/" + version + path, method, new HttpEntity<>(body, headers), String.class);
        var parsed = ok(response, expected);
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        cases.add(Map.of("id", "m2-schema-" + cases.size(), "version", version, "path", template,
                "method", method.name(), "status", response.getStatusCode().value(), "body", parsed));
        return parsed;
    }

    @Test void req_x_013_realM2SuccessErrorAndBothVersionResponsesAreCaptured() throws Exception {
        var rule = Map.of("rules", List.of(rule("ANY", "ANY", 1, 60, 120, 3, 4)));
        capture("v2", "/approval-rules", "/approval-rules", HttpMethod.PUT, 99, rule, 200);
        capture("v2", "/approval-rules", "/approval-rules", HttpMethod.GET, 99, null, 200);
        var body = Map.of("roomId", 7, "date", "2026-11-26", "timeFrom", "2026-11-26T09:00:00+08:00",
                "timeTo", "2026-11-26T10:00:00+08:00", "purpose", "schema fixture", "expectedAttendees", 2, "contactPhone", "00000000000");
        long id = capture("v2", "/room-bookings", "/room-bookings", HttpMethod.POST, 10, body, 201).path("bookingId").asLong();
        String p = "/room-bookings/" + id, t = "/room-bookings/{id}";
        capture("v2", p, t, HttpMethod.GET, 10, null, 200);
        capture("v1", p, t, HttpMethod.GET, 10, null, 200);
        capture("v2", "/room-bookings", "/room-bookings", HttpMethod.GET, 10, null, 200);
        capture("v1", "/room-bookings", "/room-bookings", HttpMethod.GET, 10, null, 200);
        capture("v2", p + ":approve", t + ":approve", HttpMethod.POST, 21, Map.of(), 403);
        capture("v2", p + ":approve", t + ":approve", HttpMethod.POST, 20, Map.of(), 200);
        claimStatus = 503;
        capture("v2", p + ":approve", t + ":approve", HttpMethod.POST, 21, Map.of(), 202);
        capture("v1", p, t, HttpMethod.GET, 10, null, 200);
        capture("v2", p, t, HttpMethod.GET, 10, null, 200);
        claimStatus = 200; assertThat(writebacks.dispatchDue(NOW.plusSeconds(1))).isEqualTo(1);
        capture("v1", p + ":cancel", t + ":cancel", HttpMethod.POST, 10, Map.of(), 409);
        capture("v2", p + ":cancel", t + ":cancel", HttpMethod.POST, 10, Map.of(), 200);
        capture("v1", p, t, HttpMethod.GET, 10, null, 200);
        capture("v2", p + ":approve", t + ":approve", HttpMethod.POST, 20, Map.of(), 200);
        capture("v2", p + ":approve", t + ":approve", HttpMethod.POST, 21, Map.of(), 200);
        capture("v2", p + "/timeline", t + "/timeline", HttpMethod.GET, 10, null, 200);
        capture("v1", p + "/timeline", t + "/timeline", HttpMethod.GET, 10, null, 409);
        capture("v2", "/compensations", "/compensations", HttpMethod.GET, 99, null, 200);
        capture("v2", "/room-bookings", "/room-bookings", HttpMethod.POST, 10, Map.of(), 400);
        capture("v1", "/room-bookings", "/room-bookings", HttpMethod.POST, 10, Map.of(), 400);
        long transfer = capture("v2", "/room-bookings", "/room-bookings", HttpMethod.POST, 10, body, 201).path("bookingId").asLong();
        capture("v2", "/room-bookings/" + transfer + ":transfer", t + ":transfer", HttpMethod.POST, 20,
                Map.of("approverId", 21, "reason", "schema fixture transfer"), 200);
        capture("v2", "/room-bookings/" + transfer + ":takeover", t + ":takeover", HttpMethod.POST, 99,
                Map.of("approverId", 20, "reason", "schema fixture takeover"), 200);
        capture("v2", "/room-bookings/" + transfer + ":reject", t + ":reject", HttpMethod.POST, 20,
                Map.of("reason", "schema fixture rejection"), 200);
        capture("v1", "/approval-flows/7", "/approval-flows/{roomId}", HttpMethod.PUT, 99, Map.of("approverId", 20), 200);
        capture("v2", "/approval-flows/7", "/approval-flows/{roomId}", HttpMethod.PUT, 99, Map.of("approverId", 20), 200);
        long conflict = capture("v2", "/room-bookings", "/room-bookings", HttpMethod.POST, 10, body, 201).path("bookingId").asLong();
        capture("v2", "/room-bookings/" + conflict + ":approve", t + ":approve", HttpMethod.POST, 20, Map.of(), 200);
        claimStatus = 409;
        capture("v2", "/room-bookings/" + conflict + ":approve", t + ":approve", HttpMethod.POST, 21, Map.of(), 409);
        capture("v2", "/room-bookings/" + conflict + "/timeline", t + "/timeline", HttpMethod.GET, 10, null, 200);
        claimStatus = 503;
        long dead = capture("v2", "/room-bookings", "/room-bookings", HttpMethod.POST, 10, body, 201).path("bookingId").asLong();
        capture("v2", "/room-bookings/" + dead + ":approve", t + ":approve", HttpMethod.POST, 20, Map.of(), 200);
        capture("v2", "/room-bookings/" + dead + ":approve", t + ":approve", HttpMethod.POST, 21, Map.of(), 202);
        long task = jdbc.queryForObject("SELECT id FROM m2_writeback_outbox WHERE booking_id=?", Long.class, dead);
        jdbc.update("UPDATE m2_writeback_outbox SET status='DEAD' WHERE id=?", task);
        capture("v2", "/compensations", "/compensations", HttpMethod.GET, 99, null, 200);
        capture("v2", "/compensations/" + task + ":retry", "/compensations/{id}:retry", HttpMethod.POST, 99,
                Map.of("kind", "RESOURCE"), 200);
        String evidence = System.getenv("M2_RESPONSE_SCHEMA_EVIDENCE");
        if (evidence != null) {
            Path file = Path.of(evidence);
            assertThat(file.isAbsolute() && !Files.isSymbolicLink(file) && !file.startsWith(Path.of("").toAbsolutePath())).isTrue();
            Files.writeString(file, JSON.writeValueAsString(Map.of("source", "actual-spring-http-testcontainers-pg", "cases", cases)));
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
        assertThat(cases).hasSize(37);
    }
}
