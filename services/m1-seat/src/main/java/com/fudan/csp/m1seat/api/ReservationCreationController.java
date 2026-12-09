package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.ReservationCreationService;
import com.fudan.csp.m1seat.domain.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class ReservationCreationController {
    public record Request(@NotNull @Positive Long seatId,@NotNull Instant timeFrom,@NotNull Instant timeTo,
            @Positive Long reuseFromReservationId) {}
    public record ReuseRequest(@NotNull @Positive Long reservationId, @NotNull Instant timeFrom) {}
    public record ImmediateRequest(@NotNull @Positive Long seatId,@NotNull @Positive Integer durationHours) {}
    private final ReservationCreationService service;
    private final boolean immediateEnabled;

    public ReservationCreationController(ReservationCreationService service, Environment environment) {
        this.service=service;
        this.immediateEnabled=environment.acceptsProfiles(Profiles.of("test & !prod"));
    }

    @GetMapping("/api/m1/v1/reservations:immediate")
    public Map<String,Boolean> immediateAvailability() {
        return Map.of("enabled",immediateEnabled);
    }

    @PostMapping("/api/m1/v1/reservations:immediate")
    @ResponseStatus(HttpStatus.CREATED)
    public ReservationCreated createImmediate(@Valid @RequestBody ImmediateRequest body,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        if(!immediateEnabled) throw new SearchFailure(404,"RESOURCE_NOT_FOUND","当前环境未开放立即预约");
        return service.createImmediate(body.seatId(),body.durationHours(),key,jwt,(String)request.getAttribute("traceId"));
    }
    @PostMapping("/api/m1/v1/reservations")
    @ResponseStatus(HttpStatus.CREATED)
    public ReservationCreated create(@Valid @RequestBody Request body,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.create(new ReservationCommand(body.seatId(),body.timeFrom(),body.timeTo(),body.reuseFromReservationId()),
                key,jwt,(String)request.getAttribute("traceId"));
    }

    @PostMapping("/api/m1/v1/reservations:reuse")
    @ResponseStatus(HttpStatus.CREATED)
    public ReservationCreated reuse(@Valid @RequestBody ReuseRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return service.reuse(body.reservationId(), body.timeFrom(), key, jwt, (String) request.getAttribute("traceId"));
    }
}
