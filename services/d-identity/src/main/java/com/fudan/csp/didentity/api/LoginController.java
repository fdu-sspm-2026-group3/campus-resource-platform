package com.fudan.csp.didentity.api;

import com.fudan.csp.didentity.application.LoginModels;
import com.fudan.csp.didentity.application.LoginService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** REQ-D-002：POST /auth/login。Controller 只做协议转换，判断与签发在 LoginService。 */
@RestController
@RequestMapping("/api/d/identity/v1")
public class LoginController {

    private final LoginService login;

    public LoginController(LoginService login) {
        this.login = login;
    }

    @PostMapping("/auth/login")
    public ResponseEntity<LoginModels.LoginResult> login(
            @RequestBody(required = false) LoginModels.LoginRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.ok(login.login(request, idempotencyKey));
    }
}
