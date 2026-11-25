package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.AutoDispatchService;
import com.fudan.csp.m3ticket.application.RepairerService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/m3/v1")
public class RepairerController {
    private final RepairerService repairers;
    private final AutoDispatchService dispatch;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    public RepairerController(RepairerService repairers, AutoDispatchService dispatch, com.fasterxml.jackson.databind.ObjectMapper json) {
        this.repairers = repairers; this.dispatch = dispatch; this.json = json;
    }
    public record CoverageRequest(@NotNull Boolean enabled, @NotNull List<String> categories, @NotNull List<Long> roomIds) {}
    public record AutoRequest(@Size(max = 500) String note, Boolean reassign) {}

    @GetMapping("/repairers")
    public Map<String, Object> list() { return Map.of("items", repairers.list()); }
    @PutMapping("/repairers/{userId}")
    public Object configure(@PathVariable long userId, @Valid @RequestBody CoverageRequest body,
            @RequestHeader("Idempotency-Key") String key, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        ApiGuards.requireValidKey(key);
        return repairers.configure(ApiGuards.currentUserId(jwt), userId, body.enabled(),
                body.categories(), body.roomIds(), key, trace(request));
    }
    @GetMapping("/tickets/{id}/candidates")
    public Map<String, Object> candidates(@PathVariable long id, HttpServletRequest request) {
        return Map.of("items", repairers.candidates(id, trace(request)));
    }
    @PostMapping("/tickets/{id}:auto-dispatch")
    public TicketStateChangeResponse auto(@PathVariable long id, @Valid @RequestBody AutoRequest body,
            @RequestHeader("Idempotency-Key") String key, @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        ApiGuards.requireValidKey(key);
        String raw = ApiGuards.serialize(json, Map.of("operation", "AUTO", "body", body));
        return TicketStateChangeResponse.from(dispatch.auto(id, ApiGuards.currentUserId(jwt), body.note(),
                Boolean.TRUE.equals(body.reassign()), key, raw, trace(request)));
    }
    private static String trace(HttpServletRequest request) { return (String) request.getAttribute("traceId"); }
}
