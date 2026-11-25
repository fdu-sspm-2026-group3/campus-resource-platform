package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.DirectoryAdminService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/identity/v1/admin")
public class DirectoryAdminController {
    private final DirectoryAdminService service;
    public DirectoryAdminController(DirectoryAdminService service) { this.service=service; }

    @GetMapping("/{kind:departments|roles|permissions}")
    public Map<String,Object> list(@AuthenticationPrincipal Jwt jwt,@PathVariable String kind,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        return service.list(IdentityPrincipal.subjectId(jwt),kind,page,size);
    }

    @PostMapping("/{kind:departments|roles|permissions}")
    public ResponseEntity<JsonNode> create(@AuthenticationPrincipal Jwt jwt,@PathVariable String kind,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        return ResponseEntity.status(201).body(service.create(IdentityPrincipal.subjectId(jwt),kind,key,body));
    }

    @PutMapping("/{kind:departments|roles|permissions}/{id}")
    public JsonNode update(@AuthenticationPrincipal Jwt jwt,@PathVariable String kind,@PathVariable long id,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        return service.update(IdentityPrincipal.subjectId(jwt),kind,id,key,body);
    }

    @DeleteMapping("/{kind:departments|roles|permissions}/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt,@PathVariable String kind,@PathVariable long id,
            @RequestHeader("Idempotency-Key") String key) {
        service.delete(IdentityPrincipal.subjectId(jwt),kind,id,key);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> unreadable(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT","请求体格式错误",request));
    }
}
