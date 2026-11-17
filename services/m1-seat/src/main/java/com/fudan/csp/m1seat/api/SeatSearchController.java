package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.SeatSearchApplicationService;
import com.fudan.csp.m1seat.domain.*;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class SeatSearchController {
    private final SeatSearchApplicationService service;
    public SeatSearchController(SeatSearchApplicationService service) { this.service=service; }
    @GetMapping("/api/m1/v1/rooms")
    public List<SeatSearchApplicationService.VisibleRoom> rooms(
            @RequestParam("from") Instant from,@RequestParam("to") Instant to,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.rooms(from,to,jwt,(String)request.getAttribute("traceId"));
    }

    @GetMapping("/api/m1/v1/rooms/{roomId}/available-seats")
    public List<SeatSearchResult> search(@PathVariable("roomId") long roomId,
            @RequestParam("from") Instant from,@RequestParam("to") Instant to,
            @RequestParam(value="powerSocketType",required=false) PowerSocketType socket,
            @RequestParam(value="floor",required=false) Integer floor,
            @RequestParam(value="minCapacity",required=false) Integer capacity,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.search(new SeatSearchCriteria(roomId,from,to,socket,floor,capacity),jwt,
                (String)request.getAttribute("traceId"));
    }
}
