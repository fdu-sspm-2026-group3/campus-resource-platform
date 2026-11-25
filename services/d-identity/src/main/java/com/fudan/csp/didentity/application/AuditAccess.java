package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import org.springframework.stereotype.Service;

/** Authorization is checked live; a signed but stale permission claim is insufficient. */
@Service
public class AuditAccess {
    private final IdentityUserRepository users;
    private final RbacAuthorization rbac;

    public AuditAccess(IdentityUserRepository users, RbacAuthorization rbac) {
        this.users=users;
        this.rbac=rbac;
    }

    public void authenticated(long user) {
        var profile=users.findProfileById(user).orElseThrow(IdentityException::unauthenticated);
        if(!profile.enabled()) throw IdentityException.accountDisabled();
    }

    public void require(long user, String permission) {
        authenticated(user);
        if(!rbac.hasPermission(user,permission)) throw forbidden();
    }

    public String service(long user, String signedService, String callerHeader) {
        require(user,"AUDIT_SUBMIT");
        String registered=users.findServiceCode(user).orElseThrow(AuditAccess::forbidden);
        if(!registered.equals(signedService) || !registered.equals(callerHeader)) throw forbidden();
        return registered;
    }

    public static IdentityException forbidden() {
        return new IdentityException(403,"FORBIDDEN_MISSING_PERMISSION","缺少操作权限或可信服务身份");
    }
}
