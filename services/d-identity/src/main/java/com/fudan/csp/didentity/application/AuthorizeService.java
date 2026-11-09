package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.domain.IdentityException;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** REQ-D-003: dynamic, read-only permission lookup against the identity database. */
@Service
public class AuthorizeService {

    private final RbacAuthorization rbac;

    public AuthorizeService(RbacAuthorization rbac) {
        this.rbac = rbac;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Decision authorize(long callerId, long subjectId, String permission) {
        // No cross-subject caller policy has been provisioned. Headers alone cannot authorize it.
        if (callerId != subjectId) {
            throw new IdentityException(403, "FORBIDDEN_MISSING_PERMISSION", "无权查询其他用户的权限");
        }
        boolean allowed = rbac.hasPermission(subjectId, permission);
        List<String> roles = rbac.resolveRoles(subjectId).stream().sorted().toList();
        return new Decision(allowed, allowed ? "PERMISSION_GRANTED" : "ROLE_MISSING", roles);
    }

    public record Decision(boolean allowed, String reason, List<String> matchedRoles) {}
}
