package com.fudan.csp.didentity.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.AdminMutation;
import com.fudan.csp.didentity.application.RbacAuthorization;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdminUserRepository {
    private static final String ORDINARY=" u.deleted_at IS NULL AND NOT EXISTS "
            +"(SELECT 1 FROM service_identity s WHERE s.user_id=u.id)";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RbacAuthorization rbac;
    public AdminUserRepository(JdbcTemplate jdbc,ObjectMapper json,RbacAuthorization rbac) {
        this.jdbc=jdbc; this.json=json; this.rbac=rbac;
    }

    public JsonNode find(long id) {
        var rows=jdbc.query("SELECT u.id,u.username,u.display_name,u.department_id,u.enabled FROM app_user u "
                +"WHERE u.id=? AND "+ORDINARY,(rs,n)->{
                    var out=json.createObjectNode().put("id",rs.getLong("id")).put("username",rs.getString("username"))
                            .put("displayName",rs.getString("display_name")).put("enabled",rs.getBoolean("enabled"));
                    out.put("departmentId",rs.getObject("department_id",Long.class));
                    return out;
                },id);
        if(rows.isEmpty()) throw AdminMutation.missing();
        var out=rows.get(0);
        out.set("roleIds",json.valueToTree(jdbc.queryForList("SELECT ur.role_id FROM user_role ur "
                +"JOIN rbac_role r ON r.id=ur.role_id AND r.deleted_at IS NULL "
                +"WHERE ur.user_id=? AND ur.deleted_at IS NULL ORDER BY ur.role_id",Long.class,id)));
        out.set("roles",json.valueToTree(rbac.resolveRoles(id).stream().sorted().toList()));
        out.set("permissions",json.valueToTree(rbac.resolvePermissions(id).stream().sorted().toList()));
        return out;
    }

    public Map<String,Object> list(int page,int size,String q,Long departmentId,boolean unassigned,Boolean enabled) {
        var where=new StringBuilder(" FROM app_user u WHERE ").append(ORDINARY);
        var args=new ArrayList<>();
        if (!q.isEmpty()) {
            where.append(" AND (strpos(lower(u.username), lower(?))>0 OR strpos(lower(u.display_name), lower(?))>0)");
            args.addAll(List.of(q,q));
        }
        if (unassigned) where.append(" AND u.department_id IS NULL");
        if (departmentId!=null) { where.append(" AND u.department_id=?"); args.add(departmentId); }
        if (enabled!=null) { where.append(" AND u.enabled=?"); args.add(enabled); }
        long total=jdbc.queryForObject("SELECT count(*)"+where,Long.class,args.toArray());
        args.add(size); args.add((long)page*size);
        var ids=jdbc.queryForList("SELECT u.id"+where+" ORDER BY u.id LIMIT ? OFFSET ?",Long.class,args.toArray());
        return Map.of("items",ids.stream().map(this::find).toList(),"total",total,"page",page,"size",size);
    }

    public boolean departmentExists(long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM department WHERE id=? "
                +"AND deleted_at IS NULL)",Boolean.class,id));
    }

    public long create(String username,String hash,String name,Long department,boolean enabled) {
        return jdbc.queryForObject("INSERT INTO app_user(username,password_hash,display_name,department_id,enabled) "
                +"VALUES (?,?,?,?,?) RETURNING id",Long.class,username,hash,name,department,enabled);
    }

    public void update(long id,String name,Long department,boolean enabled,String hash) {
        jdbc.update("UPDATE app_user SET display_name=?,department_id=?,enabled=?,updated_at=CURRENT_TIMESTAMP "
                +"WHERE id=?",name,department,enabled,id);
        if(hash!=null) jdbc.update("UPDATE app_user SET password_hash=? WHERE id=?",hash,id);
    }

    public void delete(long id) {
        jdbc.update("UPDATE app_user SET enabled=FALSE,deleted_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP WHERE id=?",id);
        jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE user_id=? AND deleted_at IS NULL",id);
    }
}
