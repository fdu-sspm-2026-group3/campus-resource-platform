package com.fudan.csp.didentity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.application.RegistrationBudget;
import com.fudan.csp.didentity.application.RegistrationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/identity/v1/auth")
public class RegistrationController {
    private final RegistrationService registration;
    private final RegistrationBudget budget;

    public RegistrationController(RegistrationService registration,RegistrationBudget budget) {
        this.registration=registration; this.budget=budget;
    }

    @PostMapping("/register")
    public ResponseEntity<JsonNode> register(@RequestBody(required=false) JsonNode body,
            @RequestHeader(value="Idempotency-Key",required=false) String key,HttpServletRequest request) {
        budget.admit(request.getRemoteAddr());
        return ResponseEntity.status(201).body(registration.register(body,key));
    }
}
