package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.ReservationCreationService;
import com.fudan.csp.m1seat.domain.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class ReservationCreationController {
    public record Request(@NotNull @Positive Long seatId,@NotNull Instant timeFrom,@NotNull Instant timeTo,
            @Positive Long reuseFromReservationId) {}
    private final ReservationCreationService service;
    public ReservationCreationController(ReservationCreationService service) { this.service=service; }
    @PostMapping("/api/m1/v1/reservations")
    @ResponseStatus(HttpStatus.CREATED)
    public ReservationCreated create(@Valid @RequestBody Request body,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.create(new ReservationCommand(body.seatId(),body.timeFrom(),body.timeTo(),body.reuseFromReservationId()),
                key,jwt,(String)request.getAttribute("traceId"));
    }
}
