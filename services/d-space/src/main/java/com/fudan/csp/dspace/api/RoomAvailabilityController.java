package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.dspace.application.RoomAvailabilityService;
import com.fudan.csp.dspace.domain.AvailabilityFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/d/space/v1/rooms")
public class RoomAvailabilityController {
    private final RoomAvailabilityService service;
    public RoomAvailabilityController(RoomAvailabilityService service) { this.service = service; }

    @PutMapping("/{roomId}/availability")
    public RoomAvailabilityService.Reply update(@PathVariable @Min(1) long roomId,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String key,
            @RequestBody JsonNode body, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        long actor;
        try { actor = Long.parseLong(jwt.getSubject()); }
        catch (NumberFormatException e) { throw new AvailabilityFailure.InvalidActor(); }
        return service.update(actor, roomId, key, parse(body), (String) request.getAttribute("traceId"));
    }

    private static RoomAvailabilityService.Change parse(JsonNode body) {
        // Do not allow Jackson's string/number coercion or undeclared actor fields.
        if (!body.isObject() || body.size() != 2 || !body.path("active").isBoolean()
                || !body.path("reason").isTextual()
                || !java.util.regex.Pattern.compile("\\S").matcher(body.path("reason").textValue()).find()) {
            throw new AvailabilityFailure.Invalid();
        }
        return new RoomAvailabilityService.Change(body.path("active").booleanValue(), body.path("reason").textValue());
    }
}
