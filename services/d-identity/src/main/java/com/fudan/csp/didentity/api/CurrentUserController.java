package com.fudan.csp.didentity.api;

import com.fudan.csp.didentity.application.CurrentUserService;
import com.fudan.csp.didentity.application.LoginModels.UserView;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** REQ-D-002：从已验签的登录凭证确定当前用户。 */
@RestController
@RequestMapping("/api/d/identity/v1")
public class CurrentUserController {

    private final CurrentUserService users;

    public CurrentUserController(CurrentUserService users) {
        this.users = users;
    }

    @GetMapping("/me")
    public UserView me(@AuthenticationPrincipal Jwt jwt) {
        return users.currentUser(IdentityPrincipal.subjectId(jwt));
    }
}
