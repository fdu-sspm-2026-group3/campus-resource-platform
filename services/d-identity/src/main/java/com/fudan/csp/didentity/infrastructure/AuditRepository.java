package com.fudan.csp.didentity.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.AuditInput;
import com.fudan.csp.didentity.domain.IdentityException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AuditRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public AuditRepository(JdbcTemplate jdbc,ObjectMapper json) {
        this.jdbc=jdbc;
        this.json=json;
    }

    public void accept(long caller,String key,AuditInput event,OffsetDateTime now) {
        jdbc.update("INSERT INTO audit_inbox(event_id,service_code,submitter_id,request_hash,payload,"
                +"received_at,next_attempt_at) VALUES (?,?,?,?,CAST(? AS jsonb),?,?) ON CONFLICT DO NOTHING",
                event.eventId(),event.service(),caller,event.hash(),event.payload(),now,now);
        String stored=jdbc.queryForObject("SELECT request_hash FROM audit_inbox WHERE event_id=?",
                String.class,event.eventId());
        if(!event.hash().equals(stored)) throw conflict();
        jdbc.update("INSERT INTO audit_request_receipt(caller_id,idempotency_key,request_hash,event_id) "
                +"VALUES (?,?,?,?) ON CONFLICT DO NOTHING",caller,key,event.hash(),event.eventId());
        String receipt=jdbc.queryForObject("SELECT request_hash FROM audit_request_receipt "
                +"WHERE caller_id=? AND idempotency_key=?",String.class,caller,key);
        if(!event.hash().equals(receipt)) throw conflict();
    }

    public record Filter(OffsetDateTime from,OffsetDateTime to,String service,Long actorId,
            String resourceType,String resourceId,int page,int size) {}

    public Map<String,Object> query(Filter filter) {
        StringBuilder where=new StringBuilder(" WHERE 1=1");
        List<Object> args=new ArrayList<>();
        condition(where,args,"occurred_at >= ?",filter.from());
        condition(where,args,"occurred_at < ?",filter.to());
        condition(where,args,"service_code = ?",filter.service());
        condition(where,args,"actor_id = ?",filter.actorId());
        condition(where,args,"resource_type = ?",filter.resourceType());
        condition(where,args,"resource_id = ?",filter.resourceId());
        long total=jdbc.queryForObject("SELECT count(*) FROM audit_event"+where,Long.class,args.toArray());
        args.add(filter.size());
        args.add((long)filter.page()*filter.size());
        List<JsonNode> items=jdbc.query("SELECT payload::text FROM audit_event"+where
                +" ORDER BY occurred_at DESC,event_id ASC LIMIT ? OFFSET ?",
                (rs,n)->parse(rs.getString(1)),args.toArray());
        return Map.of("items",items,"page",filter.page(),"size",filter.size(),"total",total);
    }

    private void condition(StringBuilder sql,List<Object> args,String clause,Object value) {
        if(value!=null) { sql.append(" AND ").append(clause); args.add(value); }
    }

    private JsonNode parse(String payload) {
        try { return json.readTree(payload); }
        catch(Exception e) { throw new IllegalStateException("已保存审计事件无法读取"); }
    }

    private IdentityException conflict() {
        return new IdentityException(409,"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY",
                "同一审计事件或请求键不能用于不同内容");
    }
}
