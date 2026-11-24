package com.fudan.csp.didentity.infrastructure;

import com.fudan.csp.didentity.domain.IdentityException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdminBindingRepository {
    private final JdbcTemplate jdbc;
    public AdminBindingRepository(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    public Set<Long> permissionIds(long role) {
        return new TreeSet<>(jdbc.queryForList("SELECT rp.permission_id FROM role_permission rp "
                +"JOIN rbac_permission p ON p.id=rp.permission_id AND p.deleted_at IS NULL "
                +"WHERE rp.role_id=? AND rp.deleted_at IS NULL ORDER BY rp.permission_id",Long.class,role));
    }

    public void validateRoles(Set<Long> ids) {
        for(long id:ids) {
            boolean active=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM rbac_role "
                    +"WHERE id=? AND deleted_at IS NULL)",Boolean.class,id));
            if(!active || serviceRole(id)) throw invalid();
        }
    }

    public Set<String> validatePermissions(Set<Long> ids) {
        Set<String> codes=new HashSet<>();
        for(long id:ids) {
            var found=jdbc.queryForList("SELECT code FROM rbac_permission WHERE id=? AND deleted_at IS NULL",String.class,id);
            if(found.size()!=1) throw invalid();
            codes.add(found.get(0));
        }
        return codes;
    }

    public boolean serviceRole(long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM user_role ur "
                +"JOIN service_identity s ON s.user_id=ur.user_id WHERE ur.role_id=?)",Boolean.class,id));
    }

    public void userRoles(long user,Set<Long> requested) {
        Set<Long> current=new HashSet<>(jdbc.queryForList("SELECT role_id FROM user_role WHERE user_id=? "
                +"AND deleted_at IS NULL",Long.class,user));
        for(long role:current) if(!requested.contains(role)) {
            jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE user_id=? AND role_id=? "
                    +"AND deleted_at IS NULL",user,role);
        }
        for(long role:requested) if(!current.contains(role)) {
            jdbc.update("INSERT INTO user_role(user_id,role_id) VALUES (?,?)",user,role);
        }
    }

    public void rolePermissions(long role,Set<Long> requested) {
        Set<Long> current=new HashSet<>(jdbc.queryForList("SELECT permission_id FROM role_permission WHERE role_id=? "
                +"AND deleted_at IS NULL",Long.class,role));
        for(long permission:current) if(!requested.contains(permission)) {
            jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=? AND permission_id=? "
                    +"AND deleted_at IS NULL",role,permission);
        }
        for(long permission:requested) if(!current.contains(permission)) {
            jdbc.update("INSERT INTO role_permission(role_id,permission_id) VALUES (?,?)",role,permission);
        }
    }

    private IdentityException invalid() { return IdentityException.invalidArgument("角色或权限无效，不能使用服务专用角色"); }
}
