package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.SeatViolationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class SeatViolationController {
    private final SeatViolationService service;
    public SeatViolationController(SeatViolationService service) {this.service=service;}

    @GetMapping("/api/m1/v1/violations")
    public SeatViolationService.ViolationPage list(
            @RequestParam(value="userId",required=false) Long userId,
            @RequestParam(value="page",defaultValue="0") int page,@RequestParam(value="size",defaultValue="20") int size,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.list(userId,page,size,jwt,(String)request.getAttribute("traceId"));
    }
}
