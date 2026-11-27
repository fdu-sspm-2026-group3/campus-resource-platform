package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.BookingSubmissionService;
import com.fudan.csp.m2room.application.BookingWorkflowService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RoomBookingController {
    private final BookingSubmissionService submissions;
    private final BookingWorkflowService workflow;
    public RoomBookingController(BookingSubmissionService submissions, BookingWorkflowService workflow) {
        this.submissions = submissions; this.workflow = workflow;
    }

    @PostMapping({"/api/m2/v1/room-bookings", "/api/m2/v2/room-bookings"})
    public ResponseEntity<JsonNode> submit(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        var receipt = submissions.submit(Long.parseLong(jwt.getSubject()), jwt.getTokenValue(), key, body,
                (String) request.getAttribute("traceId"));
        return ResponseEntity.status(receipt.status()).body(receipt.body());
    }

    @PostMapping({"/api/m2/v1/room-bookings/{id}:{action}", "/api/m2/v2/room-bookings/{id}:{action}"})
    public ResponseEntity<JsonNode> operate(@PathVariable long id, @PathVariable String action,
            @AuthenticationPrincipal Jwt jwt, @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        boolean legacy = request.getRequestURI().startsWith("/api/m2/v1/");
        if (legacy && !java.util.Set.of("approve", "reject", "cancel").contains(action)) {
            throw new com.fudan.csp.m2room.application.BookingFailure(404, "RESOURCE_NOT_FOUND", "该操作仅v2提供");
        }
        var receipt = workflow.operate(id, jwt, action, key, body, (String) request.getAttribute("traceId"), legacy);
        return ResponseEntity.status(receipt.status()).body(receipt.body());
    }

    @GetMapping({"/api/m2/v1/room-bookings/{id}", "/api/m2/v2/room-bookings/{id}"})
    public JsonNode detail(@PathVariable long id, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return workflow.detail(id, jwt, (String) request.getAttribute("traceId"));
    }

    @GetMapping({"/api/m2/v1/room-bookings", "/api/m2/v2/room-bookings"})
    public JsonNode page(@AuthenticationPrincipal Jwt jwt, HttpServletRequest request,
            @RequestParam(required = false) Long applicantId, @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "false") boolean pendingForMe,
            @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return workflow.page(jwt, (String) request.getAttribute("traceId"), applicantId, status, from, to, page, pageSize,
                request.getRequestURI().startsWith("/api/m2/v1/"), pendingForMe);
    }

    @GetMapping({"/api/m2/v1/room-bookings/{id}/timeline", "/api/m2/v2/room-bookings/{id}/timeline"})
    public JsonNode timeline(@PathVariable long id, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return workflow.timeline(id, jwt, (String) request.getAttribute("traceId"));
    }
}
