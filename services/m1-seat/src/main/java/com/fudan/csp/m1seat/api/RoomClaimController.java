package com.fudan.csp.m1seat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.application.RoomClaimService;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.Block;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class RoomClaimController {
    private final RoomClaimService claims;
    public RoomClaimController(RoomClaimService claims) { this.claims = claims; }

    @PostMapping("/api/m1/v1/room-blocks:claim")
    public ResponseEntity<JsonNode> claim(@Valid @RequestBody RoomBlockController.BlockRequest q,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestHeader(value = "X-Caller-Service", required = false) String caller,
            @AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        var result = claims.claim(new Block(q.roomId(), q.timeFrom(), q.timeTo(), q.source(), q.sourceRef(),
                q.reason(), q.requestedBy()), key, caller, jwt, (String) request.getAttribute("traceId"));
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
