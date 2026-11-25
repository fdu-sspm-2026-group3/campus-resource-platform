package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.BookingSubmissionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RoomBookingController {
    private final BookingSubmissionService submissions;
    public RoomBookingController(BookingSubmissionService submissions) { this.submissions = submissions; }

    @PostMapping("/api/m2/v1/room-bookings")
    public ResponseEntity<JsonNode> submit(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        var receipt = submissions.submit(Long.parseLong(jwt.getSubject()), jwt.getTokenValue(), key, body,
                (String) request.getAttribute("traceId"));
        return ResponseEntity.status(receipt.status()).body(receipt.body());
    }
}
