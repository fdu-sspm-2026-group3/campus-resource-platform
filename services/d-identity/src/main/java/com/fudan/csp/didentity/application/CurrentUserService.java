package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.application.LoginModels.UserView;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** REQ-D-002：读取当前资料和实时角色权限，不使用令牌签发时的权限快照。 */
@Service
public class CurrentUserService {

    private final IdentityUserRepository users;
    private final RbacAuthorization rbac;

    public CurrentUserService(IdentityUserRepository users, RbacAuthorization rbac) {
        this.users = users;
        this.rbac = rbac;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public UserView currentUser(long subjectId) {
        var profile = users.findProfileById(subjectId).orElseThrow(IdentityException::unauthenticated);
        if (!profile.enabled()) {
            throw IdentityException.accountDisabled();
        }
        return new UserView(profile.id(), profile.username(), profile.displayName(), profile.departmentId(),
                rbac.resolveRoles(subjectId).stream().sorted().toList(),
                rbac.resolvePermissions(subjectId).stream().sorted().toList());
    }
}
