package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.ResourceReservationService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.Set;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class ResourceReservationController {
    private static final Set<String> PARAMETERS = Set.of("from", "to", "roomId", "seatId", "status", "page", "size");
    private final ResourceReservationService service;
    public ResourceReservationController(ResourceReservationService service) { this.service = service; }
    @GetMapping("/api/m1/v1/operations/reservations")
    public ResourceReservationService.Page list(
            @RequestParam("from") LocalDate from, @RequestParam("to") LocalDate to,
            @RequestParam(value = "roomId", required = false) Long room,
            @RequestParam(value = "seatId", required = false) Long seat,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        if (request.getParameterMap().entrySet().stream().anyMatch(entry ->
                !PARAMETERS.contains(entry.getKey()) || entry.getValue().length != 1)) {
            throw new IllegalArgumentException("不支持的资源日程筛选参数");
        }
        return service.list(from, to, room, seat, status, page, size, jwt,
                (String) request.getAttribute("traceId"));
    }
}
