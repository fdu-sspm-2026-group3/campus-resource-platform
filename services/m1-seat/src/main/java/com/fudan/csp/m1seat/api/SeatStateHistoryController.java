package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.SeatStateHistoryService;
import com.fudan.csp.m1seat.domain.SeatStateHistory;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class SeatStateHistoryController {
    private final SeatStateHistoryService service;
    public SeatStateHistoryController(SeatStateHistoryService service) { this.service=service; }
    @GetMapping("/api/m1/v1/seat-states/{seatId}/history")
    public SeatStateHistory history(@PathVariable("seatId") long seat,
            @RequestParam(value="from",required=false) Instant from,@RequestParam(value="to",required=false) Instant to,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.history(seat,from,to,jwt,(String)request.getAttribute("traceId"));
    }
}
