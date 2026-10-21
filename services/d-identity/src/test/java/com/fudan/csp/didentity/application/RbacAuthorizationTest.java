package com.fudan.csp.didentity.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * G2-03 / REQ-D-001：通过真实身份库验证 RBAC 判定及角色、权限解析。
 *
 * <p>接口已先行提交，测试必须可编译。当前没有实现 Bean，运行期在实现数量断言处红灯；
 * 夹具先独立校验，避免把容器或迁移故障当成目标红灯。G2-04 提供实现后才会执行授权断言。</p>
 */
@SpringBootTest
@Testcontainers
@Transactional
class RbacAuthorizationTest {
    private static final Logger LOG = LoggerFactory.getLogger(RbacAuthorizationTest.class);
    private static final String ROLE = "CUSTOM_REVIEWER";
    private static final String PERMISSION = "TEST_RESOURCE_APPROVE";
    private static final String EDIT_PERMISSION = "TEST_RESOURCE_EDIT";
    private static final String DELETED_AT = "TIMESTAMPTZ '2026-10-21 00:00:00+00'";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    private Grant grant;

    @BeforeEach
    void req_d_001_prepareRealPostgresFixture() {
        long userId = user("test-rbac-user");
        long roleId = role(ROLE);
        long permissionId = permission(PERMISSION);
        long userRoleId = userRole(userId, roleId);
        long rolePermissionId = rolePermission(roleId, permissionId);
        grant = new Grant(userId, roleId, permissionId, userRoleId, rolePermissionId);

        assertThat(jdbc.queryForObject(
                "SELECT success FROM flyway_schema_history WHERE version = '1'", Boolean.class))
                .as("真实 PostgreSQL 必须已成功应用身份 V1 迁移").isTrue();
        assertThat(jdbc.queryForObject("SELECT enabled FROM app_user WHERE id = ?",
                Boolean.class, userId)).isTrue();
        assertThat(jdbc.queryForList("SELECT code FROM rbac_role WHERE id = ?",
                String.class, roleId)).containsExactly(ROLE);
        assertThat(jdbc.queryForList("SELECT code FROM rbac_permission WHERE id = ?",
                String.class, permissionId)).containsExactly(PERMISSION);
        assertThat(jdbc.queryForObject("SELECT role_id FROM user_role WHERE id = ?",
                Long.class, userRoleId)).isEqualTo(roleId);
        assertThat(jdbc.queryForObject("SELECT permission_id FROM role_permission WHERE id = ?",
                Long.class, rolePermissionId)).isEqualTo(permissionId);
        LOG.info("REQ-D-001 fixture ready: PostgreSQL 16, Flyway V1 success, five RBAC rows verified");
    }

    @Test
    void req_d_001_validCustomGrantProvidesRoleAndPermission() {
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(grant.userId(), PERMISSION)).isTrue();
        assertThat(auth.resolveRoles(grant.userId())).containsExactly(ROLE);
        assertThat(auth.resolvePermissions(grant.userId())).containsExactly(PERMISSION);
    }

    @Test
    void req_d_001_ungrantedPermissionAndRoleNameAreNotPermissions() {
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(grant.userId(), "TEST_UNASSIGNED")).isFalse();
        assertThat(auth.hasPermission(grant.userId(), ROLE)).isFalse();
        assertThat(auth.hasPermission(grant.userId(), PERMISSION.toLowerCase(Locale.ROOT))).isFalse();
        assertThat(auth.resolvePermissions(grant.userId())).containsExactly(PERMISSION);
    }

    @Test
    void req_d_001_userWithoutRoleHasNoEffectiveAccess() {
        long unboundUser = user("test-rbac-unbound");
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(unboundUser, PERMISSION)).isFalse();
        assertThat(auth.resolveRoles(unboundUser)).isEmpty();
        assertThat(auth.resolvePermissions(unboundUser)).isEmpty();
    }

    @Test
    void req_d_001_roleWithoutPermissionStillResolves() {
        long roleOnlyUser = user("test-rbac-role-only");
        long roleOnly = role("CUSTOM_NO_PERMISSIONS");
        userRole(roleOnlyUser, roleOnly);
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(roleOnlyUser, PERMISSION)).isFalse();
        assertThat(auth.resolveRoles(roleOnlyUser)).containsExactly("CUSTOM_NO_PERMISSIONS");
        assertThat(auth.resolvePermissions(roleOnlyUser)).isEmpty();
    }

    @Test
    void req_d_001_unknownUserHasNoEffectiveAccess() {
        long unknownUser = jdbc.queryForObject("SELECT max(id) + 1 FROM app_user", Long.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE id = ?",
                Long.class, unknownUser)).isZero();
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(unknownUser, PERMISSION)).isFalse();
        assertThat(auth.resolveRoles(unknownUser)).isEmpty();
        assertThat(auth.resolvePermissions(unknownUser)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(InactiveUser.class)
    void req_d_001_inactiveUserCannotResolveOrUseGrants(InactiveUser state) {
        String update = switch (state) {
            case DISABLED -> "UPDATE app_user SET enabled = FALSE WHERE id = ?";
            case SOFT_DELETED -> "UPDATE app_user SET deleted_at = " + DELETED_AT + " WHERE id = ?";
        };
        assertThat(jdbc.update(update, grant.userId())).isEqualTo(1);
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(grant.userId(), PERMISSION)).isFalse();
        assertThat(auth.resolveRoles(grant.userId())).isEmpty();
        assertThat(auth.resolvePermissions(grant.userId())).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(RevokedLink.class)
    void req_d_001_softDeletedAuthorizationDoesNotGrant(RevokedLink link) {
        String table = switch (link) {
            case ROLE -> "rbac_role";
            case PERMISSION -> "rbac_permission";
            case USER_ROLE -> "user_role";
            case ROLE_PERMISSION -> "role_permission";
        };
        long id = switch (link) {
            case ROLE -> grant.roleId();
            case PERMISSION -> grant.permissionId();
            case USER_ROLE -> grant.userRoleId();
            case ROLE_PERMISSION -> grant.rolePermissionId();
        };
        assertThat(jdbc.update("UPDATE " + table + " SET deleted_at = " + DELETED_AT + " WHERE id = ?",
                id)).isEqualTo(1);
        Set<String> expectedRoles = switch (link) {
            case ROLE, USER_ROLE -> Set.of();
            case PERMISSION, ROLE_PERMISSION -> Set.of(ROLE);
        };
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(grant.userId(), PERMISSION)).isFalse();
        assertThat(auth.resolvePermissions(grant.userId())).isEmpty();
        assertThat(auth.resolveRoles(grant.userId())).containsExactlyInAnyOrderElementsOf(expectedRoles);
    }

    @Test
    void req_d_001_multipleRolesProvideDeduplicatedPermissionUnion() {
        long editor = role("CUSTOM_EDITOR");
        long edit = permission(EDIT_PERMISSION);
        userRole(grant.userId(), editor);
        rolePermission(editor, grant.permissionId());
        rolePermission(editor, edit);
        RbacAuthorization auth = authorization();
        assertThat(auth.resolveRoles(grant.userId())).containsExactlyInAnyOrder(ROLE, "CUSTOM_EDITOR");
        assertThat(auth.resolvePermissions(grant.userId()))
                .containsExactlyInAnyOrder(PERMISSION, EDIT_PERMISSION);
        assertThat(auth.hasPermission(grant.userId(), PERMISSION)).isTrue();
        assertThat(auth.hasPermission(grant.userId(), EDIT_PERMISSION)).isTrue();
    }

    @Test
    void req_d_001_revokingOnePathRetainsAnotherValidGrant() {
        long backupRole = role("CUSTOM_BACKUP");
        userRole(grant.userId(), backupRole);
        rolePermission(backupRole, grant.permissionId());
        assertThat(jdbc.update("UPDATE role_permission SET deleted_at = " + DELETED_AT + " WHERE id = ?",
                grant.rolePermissionId())).isEqualTo(1);
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(grant.userId(), PERMISSION)).isTrue();
        assertThat(auth.resolvePermissions(grant.userId())).containsExactly(PERMISSION);
        assertThat(auth.resolveRoles(grant.userId())).containsExactlyInAnyOrder(ROLE, "CUSTOM_BACKUP");
    }

    @Test
    void req_d_001_regrantAfterSoftDeleteUsesNewActiveBinding() {
        assertThat(jdbc.update("UPDATE user_role SET deleted_at = " + DELETED_AT + " WHERE id = ?",
                grant.userRoleId())).isEqualTo(1);
        long replacement = userRole(grant.userId(), grant.roleId());
        assertThat(replacement).isNotEqualTo(grant.userRoleId());
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(grant.userId(), PERMISSION)).isTrue();
        assertThat(auth.resolveRoles(grant.userId())).containsExactly(ROLE);
        assertThat(auth.resolvePermissions(grant.userId())).containsExactly(PERMISSION);
    }

    @Test
    void req_d_001_usersDoNotInheritEachOthersPermissions() {
        long otherUser = user("test-rbac-other");
        long editor = role("CUSTOM_OTHER_EDITOR");
        long edit = permission(EDIT_PERMISSION);
        userRole(otherUser, editor);
        rolePermission(editor, edit);
        RbacAuthorization auth = authorization();
        assertThat(auth.hasPermission(grant.userId(), EDIT_PERMISSION)).isFalse();
        assertThat(auth.hasPermission(otherUser, PERMISSION)).isFalse();
        assertThat(auth.resolveRoles(grant.userId())).containsExactly(ROLE);
        assertThat(auth.resolveRoles(otherUser)).containsExactly("CUSTOM_OTHER_EDITOR");
        assertThat(auth.resolvePermissions(grant.userId())).containsExactly(PERMISSION);
        assertThat(auth.resolvePermissions(otherUser)).containsExactly(EDIT_PERMISSION);
    }

    private RbacAuthorization authorization() {
        Map<String, RbacAuthorization> implementations = context.getBeansOfType(RbacAuthorization.class);
        assertThat(implementations)
                .as("REQ-D-001: 必须恰有一个真实的 RbacAuthorization 实现 Bean")
                .hasSize(1);
        return implementations.values().iterator().next();
    }

    private long user(String username) {
        return insertId("""
                INSERT INTO app_user (username, password_hash, display_name)
                VALUES (?, 'test-only-unused-password-hash', 'RBAC test user') RETURNING id
                """, username);
    }

    private long role(String code) {
        return insertId("INSERT INTO rbac_role (code, name) VALUES (?, ?) RETURNING id", code, code);
    }

    private long permission(String code) {
        return insertId("INSERT INTO rbac_permission (code, name) VALUES (?, ?) RETURNING id", code, code);
    }

    private long userRole(long userId, long roleId) {
        return insertId("INSERT INTO user_role (user_id, role_id) VALUES (?, ?) RETURNING id", userId, roleId);
    }

    private long rolePermission(long roleId, long permissionId) {
        return insertId("INSERT INTO role_permission (role_id, permission_id) VALUES (?, ?) RETURNING id",
                roleId, permissionId);
    }

    private long insertId(String sql, Object... args) {
        Long id = jdbc.queryForObject(sql, Long.class, args);
        assertThat(id).as("真实夹具插入必须返回正数主键").isPositive();
        return id;
    }

    private record Grant(long userId, long roleId, long permissionId, long userRoleId, long rolePermissionId) {}
    private enum InactiveUser { DISABLED, SOFT_DELETED }
    private enum RevokedLink { ROLE, PERMISSION, USER_ROLE, ROLE_PERMISSION }
}
