package com.fudan.csp.m2room.api;

import com.fudan.csp.m2room.application.BookingPreviewService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class BookingPreviewController {
    private final BookingPreviewService service;
    public BookingPreviewController(BookingPreviewService service) { this.service=service; }
    @GetMapping("/api/m2/v2/room-booking-preview")
    public Map<String,Object> preview(@AuthenticationPrincipal Jwt jwt, @RequestParam long roomId,
            @RequestParam Instant from, @RequestParam Instant to, @RequestParam String purpose, HttpServletRequest request) {
        return service.preview(jwt,roomId,from,to,purpose,(String)request.getAttribute("traceId"));
    }
}
