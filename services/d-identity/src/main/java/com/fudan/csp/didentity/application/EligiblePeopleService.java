package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.domain.IdentityException;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 业务选人只公开当前合格主体的姓名与院系，不复用全量身份管理目录。 */
@Service
public class EligiblePeopleService {
    private final JdbcTemplate jdbc;
    private final AuditAccess access;
    private final RbacAuthorization rbac;
    public EligiblePeopleService(JdbcTemplate jdbc, AuditAccess access, RbacAuthorization rbac) {
        this.jdbc=jdbc; this.access=access; this.rbac=rbac;
    }
    public record Person(long id, String displayName, String departmentName) {}
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> list(long actor, String permission, String q, int page, int size) {
        return list(actor,permission,q,page,size,null);
    }
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> list(long actor, String permission, String q, int page, int size, Long personId) {
        access.authenticated(actor);
        if (!List.of("ROOM_BOOKING_APPROVE","TICKET_REPAIR").contains(permission)
                || q == null || q.length()>50 || page<0 || size<1 || size>100 || personId!=null && personId<1)
            throw IdentityException.invalidArgument("人员查询参数无效");
        boolean approval=permission.equals("ROOM_BOOKING_APPROVE");
        if (!(approval
                ? rbac.hasPermission(actor,"ROOM_BOOKING_APPROVE") || rbac.hasPermission(actor,"IDENTITY_MANAGE")
                : rbac.hasPermission(actor,"TICKET_DISPATCH") || rbac.hasPermission(actor,"TICKET_MANAGE")))
            throw AuditAccess.forbidden();
        String where="""
                FROM app_user u LEFT JOIN department d ON d.id=u.department_id AND d.deleted_at IS NULL
                WHERE u.enabled AND u.deleted_at IS NULL
                  AND NOT EXISTS(SELECT 1 FROM service_identity si WHERE si.user_id=u.id)
                  AND strpos(lower(u.display_name),lower(?))>0
                  AND (CAST(? AS bigint) IS NULL OR u.id=CAST(? AS bigint))
                  AND EXISTS(SELECT 1 FROM user_role ur
                    JOIN rbac_role r ON r.id=ur.role_id AND r.deleted_at IS NULL
                    JOIN role_permission rp ON rp.role_id=r.id AND rp.deleted_at IS NULL
                    JOIN rbac_permission p ON p.id=rp.permission_id AND p.deleted_at IS NULL
                    WHERE ur.user_id=u.id AND ur.deleted_at IS NULL AND p.code=?)
                """;
        long total=jdbc.queryForObject("SELECT count(*) "+where,Long.class,q,personId,personId,permission);
        var items=jdbc.query("SELECT u.id,u.display_name,d.name "+where+" ORDER BY u.display_name,u.id LIMIT ? OFFSET ?",
                (rs,n)->new Person(rs.getLong(1),rs.getString(2),rs.getString(3)),q,personId,personId,permission,size,(long)page*size);
        return Map.of("items",items,"total",total,"page",page,"size",size);
    }
}
