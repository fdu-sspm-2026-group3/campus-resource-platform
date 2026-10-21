package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.domain.RbacRepository;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** REQ-D-001：按有效权限集合判定，不将角色名称解释为隐含权限。 */
@Service
@Transactional(readOnly = true)
public class RbacAuthorizationService implements RbacAuthorization {
    private final RbacRepository repository;

    public RbacAuthorizationService(RbacRepository repository) {
        this.repository = repository;
    }

    @Override
    public boolean hasPermission(long subjectId, String permissionCode) {
        return permissionCode != null && resolvePermissions(subjectId).contains(permissionCode);
    }

    @Override
    public Set<String> resolveRoles(long subjectId) {
        return repository.findRoleCodes(subjectId);
    }

    @Override
    public Set<String> resolvePermissions(long subjectId) {
        return repository.findPermissionCodes(subjectId);
    }
}
