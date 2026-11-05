package com.fudan.csp.m1seat.api;

import com.fudan.csp.m1seat.application.CheckinService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class CheckinController {
    public record Request(@NotNull @Positive Long reservationId,@NotBlank @Size(max=256) String code) {}
    private final CheckinService service;
    public CheckinController(CheckinService service) {this.service=service;}
    @GetMapping("/api/m1/v1/rooms/{roomId}/checkin-code")
    public ResponseEntity<CheckinService.Code> code(@PathVariable long roomId,
            @RequestHeader(value="Authorization",required=false) String authorization) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.code(roomId,authorization));
    }
    @PostMapping("/api/m1/v1/checkins")
    public CheckinService.Result check(@Valid @RequestBody Request body,
            @RequestHeader(value="Idempotency-Key",required=false) String key,@AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return service.check(body.reservationId(),body.code(),key,jwt,(String)request.getAttribute("traceId"));
    }
}
