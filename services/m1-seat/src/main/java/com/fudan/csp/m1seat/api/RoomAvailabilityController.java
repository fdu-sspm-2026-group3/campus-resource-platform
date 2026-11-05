package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.RoomAvailabilityService;
import com.fudan.csp.m1seat.domain.*;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class RoomAvailabilityController {
    private final RoomAvailabilityService service;
    public RoomAvailabilityController(RoomAvailabilityService service) { this.service=service; }
    @GetMapping("/api/m1/v1/availability-check")
    public RoomAvailabilityResult check(@RequestParam("roomId") long room,
            @RequestParam("from") Instant from,@RequestParam("to") Instant to,
            @RequestHeader(value="X-Caller-Service",required=false) String caller,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.check(new SeatSearchCriteria(room,from,to,null,null,null),caller,jwt,(String)request.getAttribute("traceId"));
    }
}
