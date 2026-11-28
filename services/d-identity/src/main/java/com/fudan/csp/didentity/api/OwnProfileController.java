package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.OwnProfileService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/identity/v1/me")
public class OwnProfileController {
    private final OwnProfileService profiles;
    public OwnProfileController(OwnProfileService profiles) { this.profiles=profiles; }
    @GetMapping("/profile")
    public JsonNode read(@AuthenticationPrincipal Jwt jwt) {
        return profiles.read(IdentityPrincipal.subjectId(jwt));
    }
    @PutMapping("/profile")
    public JsonNode save(@AuthenticationPrincipal Jwt jwt,@RequestBody(required=false) JsonNode body,
            @RequestHeader(value="Idempotency-Key",required=false) String key) {
        return profiles.update(IdentityPrincipal.subjectId(jwt),key,body);
    }
    @PostMapping("/password")
    public JsonNode password(@AuthenticationPrincipal Jwt jwt,@RequestBody(required=false) JsonNode body,
            @RequestHeader(value="Idempotency-Key",required=false) String key) {
        return profiles.password(IdentityPrincipal.subjectId(jwt),key,body);
    }
}
