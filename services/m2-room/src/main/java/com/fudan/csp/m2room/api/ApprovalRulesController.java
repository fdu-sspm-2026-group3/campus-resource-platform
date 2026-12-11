package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.application.ApprovalRulesService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class ApprovalRulesController {
    private final ApprovalRulesService service;
    public ApprovalRulesController(ApprovalRulesService service) { this.service = service; }
    @GetMapping("/api/m2/v2/approval-rules")
    public JsonNode list(@AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        return service.list(jwt, (String) request.getAttribute("traceId"));
    }
    @GetMapping("/api/m2/v2/approval-rules/versions")
    public JsonNode versions(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int pageSize, HttpServletRequest request) {
        return service.versions(jwt, page, pageSize, (String) request.getAttribute("traceId"));
    }
    @GetMapping("/api/m2/v2/approval-rules/versions/{version}")
    public JsonNode version(@AuthenticationPrincipal Jwt jwt, @PathVariable("version") long version,
            HttpServletRequest request) {
        return service.version(jwt, version, (String) request.getAttribute("traceId"));
    }
    @PutMapping("/api/m2/v2/approval-rules")
    public JsonNode configure(@AuthenticationPrincipal Jwt jwt, @RequestHeader(value="Idempotency-Key", required=false) String key,
            @RequestBody(required=false) JsonNode body, HttpServletRequest request) {
        return service.configure(jwt, key, body, (String) request.getAttribute("traceId"));
    }
}
