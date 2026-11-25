package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.BookingCompensations;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class BookingCompensationsController {
    private final BookingCompensations service;
    public BookingCompensationsController(BookingCompensations service) { this.service = service; }
    @GetMapping("/api/m2/v1/compensations")
    public JsonNode page(@AuthenticationPrincipal Jwt jwt, HttpServletRequest r) {
        return service.page(jwt, (String) r.getAttribute("traceId"));
    }
    @PostMapping("/api/m2/v1/compensations/{id}:retry")
    public JsonNode retry(@PathVariable long id, @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value="Idempotency-Key", required=false) String key, @RequestBody(required=false) JsonNode body,
            HttpServletRequest r) {
        return service.retry(id, jwt, key, body, (String) r.getAttribute("traceId"));
    }
}
