package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** REQ-D-003: dynamic, read-only permission lookup against the identity database. */
@Service
public class AuthorizeService {

    private final RbacAuthorization rbac;
    private final AuditAccess access;
    private final IdentityUserRepository users;

    public AuthorizeService(RbacAuthorization rbac, AuditAccess access, IdentityUserRepository users) {
        this.rbac = rbac;
        this.access = access;
        this.users = users;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Decision authorize(long callerId, long subjectId, String permission,
            String signedService, String callerHeader) {
        if (callerId != subjectId) {
            access.require(callerId, "IDENTITY_AUTHORIZE_ANY");
            var registered = users.findServiceCode(callerId);
            // An old service token must not become an ordinary privileged account after unbinding.
            if (signedService != null || registered.isPresent()) {
                String service = registered.orElseThrow(AuditAccess::forbidden);
                if (!service.equals(signedService) || !service.equals(callerHeader)) {
                    throw AuditAccess.forbidden();
                }
            }
        }
        boolean allowed = rbac.hasPermission(subjectId, permission);
        List<String> roles = rbac.resolveRoles(subjectId).stream().sorted().toList();
        return new Decision(allowed, allowed ? "PERMISSION_GRANTED" : "ROLE_MISSING", roles);
    }

    public record Decision(boolean allowed, String reason, List<String> matchedRoles) {}
}
