package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.RoomBookingSubmissionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RoomBookingSubmissionController {
    private final RoomBookingSubmissionService submissions;

    public RoomBookingSubmissionController(RoomBookingSubmissionService submissions) { this.submissions = submissions; }

    @PostMapping("/api/m2/v1/room-bookings")
    public ResponseEntity<JsonNode> submit(@RequestBody JsonNode body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        var command = CreateBookingRequest.parse(body).command(Long.parseLong(jwt.getSubject()), key);
        var result = submissions.submit(command, jwt.getTokenValue(), (String) request.getAttribute("traceId"));
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
