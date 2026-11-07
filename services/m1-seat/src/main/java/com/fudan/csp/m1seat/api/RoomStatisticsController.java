package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.RoomStatisticsService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RoomStatisticsController {
    private final RoomStatisticsService service;

    public RoomStatisticsController(RoomStatisticsService service) {
        this.service = service;
    }

    @GetMapping("/api/m1/v1/statistics/rooms")
    public RoomStatisticsService.Report report(
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(value = "roomId", required = false) Long roomId,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return service.report(from, to, roomId, jwt, (String) request.getAttribute("traceId"));
    }
}
