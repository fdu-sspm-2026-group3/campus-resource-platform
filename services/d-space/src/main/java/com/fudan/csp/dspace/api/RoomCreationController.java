package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.dspace.application.RoomCreationService;
import com.fudan.csp.dspace.domain.AvailabilityFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/d/space/v1/rooms")
public class RoomCreationController {
    private final RoomCreationService service;
    public RoomCreationController(RoomCreationService service) { this.service = service; }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RoomCreationService.Reply create(@RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String key,
            @RequestBody JsonNode body, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        long actor;
        try { actor = Long.parseLong(jwt.getSubject()); }
        catch (NumberFormatException e) { throw new AvailabilityFailure.InvalidActor(); }
        return service.create(actor, key, body, (String) request.getAttribute("traceId"));
    }
}
