package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.ApprovalFlowService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
public class ApprovalFlowController {
    private final ApprovalFlowService flows;
    public ApprovalFlowController(ApprovalFlowService flows) { this.flows = flows; }
    @PutMapping({"/api/m2/v1/approval-flows/{roomId}", "/api/m2/v2/approval-flows/{roomId}"})
    public JsonNode configure(@PathVariable long roomId, @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        return flows.configure(roomId, jwt, key, body, (String) request.getAttribute("traceId"));
    }
}
