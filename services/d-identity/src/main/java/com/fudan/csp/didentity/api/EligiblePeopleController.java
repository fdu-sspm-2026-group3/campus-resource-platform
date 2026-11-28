package com.fudan.csp.didentity.api;

import com.fudan.csp.didentity.application.EligiblePeopleService;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class EligiblePeopleController {
    private final EligiblePeopleService people;
    public EligiblePeopleController(EligiblePeopleService people) { this.people=people; }
    @GetMapping("/api/d/identity/v1/people/eligible")
    public Map<String,Object> list(@AuthenticationPrincipal Jwt jwt, @RequestParam String permission,
            @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size, @RequestParam(required=false) Long personId) {
        return people.list(IdentityPrincipal.subjectId(jwt),permission,q,page,size,personId);
    }
}
