package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.DeadRecoveryService;
import com.fudan.csp.m3ticket.infrastructure.TicketAuditRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/m3/v1")
public class DeadRecoveryController {
    private final DeadRecoveryService service;
    private final TicketAuditRepository audits;
    public DeadRecoveryController(DeadRecoveryService service, TicketAuditRepository audits) {
        this.service = service; this.audits = audits;
    }
    public record RecoveryRequest(@NotBlank @Size(min = 5, max = 500) String reason) {}
    @GetMapping("/audit-outbox")
    public Object pending() { return audits.pending(); }
    @PostMapping("/outbox/{id}:retry")
    public Object business(@PathVariable long id, @Valid @RequestBody RecoveryRequest body,
            @RequestHeader("Idempotency-Key") String key, @AuthenticationPrincipal Jwt jwt) {
        ApiGuards.requireValidKey(key);
        return service.recover(false, id, ApiGuards.currentUserId(jwt), body.reason(), key);
    }
    @PostMapping("/audit-outbox/{id}:retry")
    public Object audit(@PathVariable long id, @Valid @RequestBody RecoveryRequest body,
            @RequestHeader("Idempotency-Key") String key, @AuthenticationPrincipal Jwt jwt) {
        ApiGuards.requireValidKey(key);
        return service.recover(true, id, ApiGuards.currentUserId(jwt), body.reason(), key);
    }
}
