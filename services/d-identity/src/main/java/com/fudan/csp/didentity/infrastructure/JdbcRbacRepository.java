package com.fudan.csp.didentity.infrastructure;

import com.fudan.csp.didentity.domain.RbacRepository;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** REQ-D-001：只从身份库读取有效授权关联，不查询用户凭据或个人资料。 */
@Repository
public class JdbcRbacRepository implements RbacRepository {
    // 角色独立于权限读取，避免把“有角色但尚无权限”错误折叠成“无角色”。
    private static final String ROLES = """
            SELECT DISTINCT r.code
              FROM app_user u
              JOIN user_role ur ON ur.user_id = u.id AND ur.deleted_at IS NULL
              JOIN rbac_role r ON r.id = ur.role_id AND r.deleted_at IS NULL
             WHERE u.id = ? AND u.enabled = TRUE AND u.deleted_at IS NULL
            """;

    private static final String PERMISSIONS = """
            SELECT DISTINCT p.code
              FROM app_user u
              JOIN user_role ur ON ur.user_id = u.id AND ur.deleted_at IS NULL
              JOIN rbac_role r ON r.id = ur.role_id AND r.deleted_at IS NULL
              JOIN role_permission rp ON rp.role_id = r.id AND rp.deleted_at IS NULL
              JOIN rbac_permission p ON p.id = rp.permission_id AND p.deleted_at IS NULL
             WHERE u.id = ? AND u.enabled = TRUE AND u.deleted_at IS NULL
            """;

    private final JdbcTemplate jdbc;

    public JdbcRbacRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Set<String> findRoleCodes(long subjectId) {
        return Set.copyOf(jdbc.queryForList(ROLES, String.class, subjectId));
    }

    @Override
    public Set<String> findPermissionCodes(long subjectId) {
        return Set.copyOf(jdbc.queryForList(PERMISSIONS, String.class, subjectId));
    }
}
