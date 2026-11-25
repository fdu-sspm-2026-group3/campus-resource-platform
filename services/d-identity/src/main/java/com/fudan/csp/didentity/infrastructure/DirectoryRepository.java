package com.fudan.csp.didentity.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.AdminMutation;
import com.fudan.csp.didentity.domain.IdentityException;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Table identifiers come only from this closed mapping, never from arbitrary client input. */
@Repository
public class DirectoryRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public DirectoryRepository(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    private String table(String kind) {
        return switch(kind) {
            case "departments" -> "department";
            case "roles" -> "rbac_role";
            case "permissions" -> "rbac_permission";
            default -> throw IdentityException.invalidArgument("目录类型无效");
        };
    }

    public JsonNode find(String kind,long id) {
        String builtin=kind.equals("departments")?"FALSE":"built_in";
        return jdbc.query("SELECT id,code,name,description,"+builtin+" AS builtin FROM "+table(kind)
                +" WHERE id=? AND deleted_at IS NULL",(rs,n)->{
                    var row=json.createObjectNode().put("id",rs.getLong("id")).put("code",rs.getString("code"))
                            .put("name",rs.getString("name")).put("builtIn",rs.getBoolean("builtin"));
                    row.put("description",rs.getString("description"));
                    boolean serviceOwned=kind.equals("roles") && Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT EXISTS(SELECT 1 FROM user_role ur JOIN service_identity s ON s.user_id=ur.user_id "
                            +"WHERE ur.role_id=?)",Boolean.class,id));
                    row.put("serviceOwned",serviceOwned);
                    return (JsonNode)row;
                },id).stream().findFirst().orElseThrow(AdminMutation::missing);
    }

    public Map<String,Object> list(String kind,int page,int size) {
        String table=table(kind);
        long total=jdbc.queryForObject("SELECT count(*) FROM "+table+" WHERE deleted_at IS NULL",Long.class);
        var ids=jdbc.queryForList("SELECT id FROM "+table+" WHERE deleted_at IS NULL ORDER BY id LIMIT ? OFFSET ?",
                Long.class,size,(long)page*size);
        return Map.of("items",ids.stream().map(id->find(kind,id)).toList(),"total",total,"page",page,"size",size);
    }

    public JsonNode create(String kind,String code,String name,String description) {
        long id=jdbc.queryForObject("INSERT INTO "+table(kind)+"(code,name,description) VALUES (?,?,?) RETURNING id",
                Long.class,code,name,description);
        return find(kind,id);
    }

    public JsonNode update(String kind,long id,String name,String description) {
        int changed=jdbc.update("UPDATE "+table(kind)+" SET name=?,description=?,updated_at=CURRENT_TIMESTAMP "
                +"WHERE id=? AND deleted_at IS NULL",name,description,id);
        if(changed!=1) throw AdminMutation.missing();
        return find(kind,id);
    }

    public void delete(String kind,long id) {
        if(kind.equals("departments") && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM app_user WHERE department_id=? AND deleted_at IS NULL)",Boolean.class,id))) {
            throw AdminMutation.conflict("院系仍被用户引用，请先调整用户院系");
        }
        jdbc.update("UPDATE "+table(kind)+" SET deleted_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP WHERE id=?",id);
        if(kind.equals("roles")) {
            jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=? AND deleted_at IS NULL",id);
            jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=? AND deleted_at IS NULL",id);
        } else if(kind.equals("permissions")) {
            jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id=? AND deleted_at IS NULL",id);
        }
    }
}
