package com.fudan.csp.didentity.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdminChangeRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public AdminChangeRepository(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    public Map<String,Object> list(String kind,Long resource,int page,int size) {
        String where=" WHERE 1=1";
        List<Object> args=new ArrayList<>();
        if(kind!=null) { where+=" AND resource_kind=?"; args.add(kind); }
        if(resource!=null) { where+=" AND resource_id=?"; args.add(resource); }
        long total=jdbc.queryForObject("SELECT count(*) FROM identity_change"+where,Long.class,args.toArray());
        args.add(size); args.add((long)page*size);
        var items=jdbc.query("SELECT id,actor_id,resource_kind,resource_id,action,before_value::text,after_value::text,"
                +"created_at FROM identity_change"+where+" ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",(rs,n)->{
                    var out=json.createObjectNode().put("id",rs.getLong("id")).put("actorId",rs.getLong("actor_id"))
                            .put("resourceKind",rs.getString("resource_kind")).put("resourceId",rs.getLong("resource_id"))
                            .put("action",rs.getString("action")).put("createdAt",rs.getObject("created_at",java.time.OffsetDateTime.class).toString());
                    out.set("before",parse(rs.getString("before_value")));
                    out.set("after",parse(rs.getString("after_value")));
                    return (JsonNode)out;
                },args.toArray());
        return Map.of("items",items,"total",total,"page",page,"size",size);
    }

    private JsonNode parse(String value) {
        if(value==null) return json.nullNode();
        try { return json.readTree(value); } catch(Exception e) { throw new IllegalStateException("管理历史无法读取"); }
    }
}
