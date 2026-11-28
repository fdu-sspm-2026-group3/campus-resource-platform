package com.fudan.csp.didentity.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OwnProfileRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public OwnProfileRepository(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    public JsonNode read(long id) {
        return jdbc.query("""
                SELECT u.id,u.username,u.display_name,u.department_id,d.name department_name,
                       p.phone,p.email,p.avatar,p.preferences::text,p.version,p.updated_at
                  FROM app_user u LEFT JOIN department d ON d.id=u.department_id AND d.deleted_at IS NULL
                  LEFT JOIN own_profile p ON p.user_id=u.id AND p.deleted_at IS NULL WHERE u.id=?
                """,(rs,n)->{
                    var result=json.createObjectNode().put("id",rs.getLong("id"))
                            .put("username",rs.getString("username")).put("displayName",rs.getString("display_name"));
                    Long department=rs.getObject("department_id",Long.class);
                    if(department==null) result.putNull("departmentId"); else result.put("departmentId",department);
                    result.put("departmentName",rs.getString("department_name"))
                            .put("departmentStatus",department==null?"UNASSIGNED":"ASSIGNED")
                            .put("phone",rs.getString("phone")).put("email",rs.getString("email"))
                            .put("avatar",rs.getString("avatar")).put("contactsVerified",false)
                            .put("version",rs.getLong("version"));
                    var updated=rs.getObject("updated_at",OffsetDateTime.class);
                    result.put("updatedAt",updated==null?null:updated.toString());
                    String preferences=rs.getString("preferences");
                    try {
                        if(preferences!=null) result.set("preferences",json.readTree(preferences));
                        else result.putObject("preferences").put("defaultWorkspace","personal")
                                .putNull("preferredRoomId").put("powerSocketType","").putArray("favoriteRoomIds");
                    } catch(Exception e) { throw new IllegalStateException("本人偏好不可读"); }
                    return result;
                },id).stream().findFirst().orElseThrow();
    }

    public void save(long id,JsonNode body,long version,OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO own_profile(user_id,phone,email,avatar,preferences,version,updated_at)
                VALUES (?,?,?,?,CAST(? AS jsonb),?,?)
                ON CONFLICT(user_id) DO UPDATE SET phone=EXCLUDED.phone,email=EXCLUDED.email,
                avatar=EXCLUDED.avatar,preferences=EXCLUDED.preferences,version=EXCLUDED.version,
                updated_at=EXCLUDED.updated_at,deleted_at=NULL
                """,id,nullable(body,"phone"),nullable(body,"email"),nullable(body,"avatar"),
                body.path("preferences").toString(),version,now);
        jdbc.update("UPDATE app_user SET display_name=?,updated_at=? WHERE id=?",
                body.path("displayName").asText().strip(),now,id);
    }

    public String passwordHash(long id) {
        return jdbc.queryForObject("SELECT password_hash FROM app_user WHERE id=?",String.class,id);
    }
    public void password(long id,String encoded,OffsetDateTime now) {
        jdbc.update("UPDATE app_user SET password_hash=?,updated_at=? WHERE id=?",encoded,now,id);
    }
    private String nullable(JsonNode body,String key) { return body.path(key).isNull()?null:body.path(key).asText(); }
}
