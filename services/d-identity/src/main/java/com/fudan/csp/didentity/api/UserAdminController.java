package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.BindingAdminService;
import com.fudan.csp.didentity.application.UserAdminService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/identity/v1/admin")
public class UserAdminController {
    private final UserAdminService users;
    private final BindingAdminService bindings;
    public UserAdminController(UserAdminService users,BindingAdminService bindings) {
        this.users=users; this.bindings=bindings;
    }

    @GetMapping("/users")
    public Map<String,Object> list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,
            @RequestParam(required=false) String q,@RequestParam(required=false) Long departmentId,
            @RequestParam(defaultValue="false") boolean unassigned,@RequestParam(required=false) Boolean enabled) {
        return users.list(IdentityPrincipal.subjectId(jwt),page,size,q,departmentId,unassigned,enabled);
    }

    @GetMapping("/users/{id}")
    public JsonNode get(@AuthenticationPrincipal Jwt jwt,@PathVariable long id) {
        return users.get(IdentityPrincipal.subjectId(jwt),id);
    }

    @PostMapping("/users")
    public ResponseEntity<JsonNode> create(@AuthenticationPrincipal Jwt jwt,@RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        return ResponseEntity.status(201).body(users.create(IdentityPrincipal.subjectId(jwt),key,body));
    }

    @PutMapping("/users/{id}")
    public JsonNode update(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        return users.update(IdentityPrincipal.subjectId(jwt),id,key,body);
    }

    @DeleteMapping("/users/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,
            @RequestHeader("Idempotency-Key") String key) {
        users.delete(IdentityPrincipal.subjectId(jwt),id,key);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/users/{id}/roles")
    public JsonNode roles(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        return users.roles(IdentityPrincipal.subjectId(jwt),id,key,body);
    }

    @GetMapping("/roles/{id}/permissions")
    public JsonNode permissions(@AuthenticationPrincipal Jwt jwt,@PathVariable long id) {
        return bindings.get(IdentityPrincipal.subjectId(jwt),id);
    }

    @PutMapping("/roles/{id}/permissions")
    public JsonNode permissions(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        return bindings.replace(IdentityPrincipal.subjectId(jwt),id,key,body);
    }

    @GetMapping("/changes")
    public Map<String,Object> changes(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(required=false) String resourceKind,@RequestParam(required=false) Long resourceId,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        return bindings.changes(IdentityPrincipal.subjectId(jwt),resourceKind,resourceId,page,size);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> unreadable(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_ARGUMENT","请求体格式错误",request));
    }
}
