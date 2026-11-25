package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/identity/v1/audit-events")
public class AuditController {
    private final AuditService audit;

    public AuditController(AuditService audit) { this.audit=audit; }

    @PostMapping
    public ResponseEntity<Void> accept(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value="X-Caller-Service",required=false) String caller,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestBody(required=false) JsonNode body) {
        audit.accept(IdentityPrincipal.subjectId(jwt),jwt.getClaimAsString("service"),caller,key,body);
        return ResponseEntity.accepted().build();
    }

    @GetMapping
    public Map<String,Object> query(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(required=false) String from,@RequestParam(required=false) String to,
            @RequestParam(required=false) String service,@RequestParam(required=false) Long actorId,
            @RequestParam(required=false) String resourceType,@RequestParam(required=false) String resourceId,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        return audit.query(IdentityPrincipal.subjectId(jwt),from,to,service,actorId,resourceType,resourceId,page,size);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> invalidBody(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT","审计请求体格式无效",request));
    }
}
