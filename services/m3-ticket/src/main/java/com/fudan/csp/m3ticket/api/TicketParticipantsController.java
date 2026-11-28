package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.TicketParticipantsService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class TicketParticipantsController {
    private final TicketParticipantsService participants;
    public TicketParticipantsController(TicketParticipantsService participants){this.participants=participants;}
    @GetMapping("/api/m3/v1/tickets/{id}/participants")
    public Map<String,Object> names(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,HttpServletRequest request) {
        return participants.names(id,ApiGuards.currentUserId(jwt),ApiGuards.isAdmin(jwt),
                (String)request.getAttribute("traceId"));
    }
}
