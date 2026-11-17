package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.ReservationHistoryService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/m1/v1/reservations")
public class ReservationHistoryController {
    private final ReservationHistoryService service;

    public ReservationHistoryController(ReservationHistoryService service) {
        this.service = service;
    }

    @GetMapping
    public ReservationHistoryService.Page list(@RequestParam(value = "userId", required = false) Long user,
            @RequestParam(value = "from", required = false) Instant from,
            @RequestParam(value = "to", required = false) Instant to,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return service.list(user, from, to, page, size, jwt, (String) request.getAttribute("traceId"));
    }

    @GetMapping("/{id}")
    public ReservationHistoryService.Reservation detail(@PathVariable("id") long id,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return service.detail(id, jwt, (String) request.getAttribute("traceId"));
    }
}
