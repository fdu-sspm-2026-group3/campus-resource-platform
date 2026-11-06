package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.ReservationCancellationService;
import com.fudan.csp.m1seat.domain.ReservationCreated;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class ReservationCancellationController {
    private final ReservationCancellationService service;
    public ReservationCancellationController(ReservationCancellationService service) {this.service=service;}
    @PostMapping("/api/m1/v1/reservations/{id}:cancel")
    public ReservationCreated cancel(@PathVariable long id,@RequestHeader(value="Idempotency-Key",required=false) String key,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.cancel(id,key,jwt,(String)request.getAttribute("traceId"));
    }
}
