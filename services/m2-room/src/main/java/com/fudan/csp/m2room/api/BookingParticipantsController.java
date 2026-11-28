package com.fudan.csp.m2room.api;

import com.fudan.csp.m2room.application.BookingParticipantsService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class BookingParticipantsController {
    private final BookingParticipantsService participants;
    public BookingParticipantsController(BookingParticipantsService participants){this.participants=participants;}
    @GetMapping("/api/m2/v2/room-bookings/{id}/participants")
    public Map<String,Object> names(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return participants.names(id,jwt,(String)request.getAttribute("traceId"));
    }
}
