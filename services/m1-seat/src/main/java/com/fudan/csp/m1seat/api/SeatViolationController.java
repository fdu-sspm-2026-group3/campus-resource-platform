package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.SeatViolationService;
import com.fudan.csp.m1seat.infrastructure.ViolationReleaseRepository;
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

    @GetMapping("/api/m1/v1/violations/restriction")
    public SeatViolationService.RestrictionView current(@RequestParam(value="userId",required=false) Long userId,
            @AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.current(userId,jwt,(String)request.getAttribute("traceId"));
    }

    @PostMapping("/api/m1/v1/violations/restrictions/{userId}:release")
    public ViolationReleaseRepository.Result release(@PathVariable long userId,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestBody SeatViolationService.ReleaseCommand body,@AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.release(userId,key,body,jwt,(String)request.getAttribute("traceId"));
    }
}
