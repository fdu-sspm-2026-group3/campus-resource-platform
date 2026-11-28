package com.fudan.csp.didentity.api;

import com.fudan.csp.didentity.application.PersonLabelsService;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class PersonLabelsController {
    private final PersonLabelsService labels;
    public PersonLabelsController(PersonLabelsService labels){this.labels=labels;}
    @GetMapping("/api/d/identity/v1/people/labels")
    public Map<String,Object> labels(@AuthenticationPrincipal Jwt jwt,@RequestParam String ids,
            @RequestHeader(value="X-Caller-Service",required=false) String caller) {
        return labels.labels(IdentityPrincipal.subjectId(jwt),jwt.getClaimAsString("service"),caller,ids);
    }
}
