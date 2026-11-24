package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.ServiceAccountService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/identity/v1/admin/service-accounts")
public class ServiceAccountController {
    private final ServiceAccountService accounts;
    public ServiceAccountController(ServiceAccountService accounts) { this.accounts=accounts; }

    @GetMapping
    public Map<String,Object> list(@AuthenticationPrincipal Jwt jwt) {
        return Map.of("items",accounts.list(IdentityPrincipal.subjectId(jwt)));
    }

    @PostMapping
    public ResponseEntity<JsonNode> create(@AuthenticationPrincipal Jwt jwt,@RequestBody JsonNode body,
            @RequestHeader(value="Idempotency-Key",required=false) String key) {
        return ResponseEntity.status(201).body(accounts.create(IdentityPrincipal.subjectId(jwt),key,body));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,
            @RequestHeader(value="Idempotency-Key",required=false) String key) {
        accounts.revoke(IdentityPrincipal.subjectId(jwt),id,key);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> invalidBody(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT","服务账号请求体格式错误",request));
    }
}
