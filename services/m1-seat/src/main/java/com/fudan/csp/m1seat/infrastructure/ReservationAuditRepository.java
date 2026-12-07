package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 审计意图属于原始业务事务，HTTP重试和回执重放不重复创建。 */
@Repository
public class ReservationAuditRepository {
    public enum Kind {
        CREATED("created","RESERVED"), CANCELLED("cancelled","CANCELLED"),
        CHECKED_IN("checked-in","CHECKED_IN"), VIOLATED("violated","VIOLATED"),
        COMPLETED("completed","COMPLETED"), MAINTENANCE_CANCELLED("maintenance-cancelled","CANCELLED");
        private final String suffix,status;
        Kind(String suffix,String status) {this.suffix=suffix; this.status=status;}
    }
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public ReservationAuditRepository(JdbcTemplate jdbc,ObjectMapper json) {this.jdbc=jdbc; this.json=json;}
    public void enqueue(long reservation,Kind kind,String before,Long actor,Instant now,String trace) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("预约审计必须与业务同事务提交");
        boolean system=kind==Kind.VIOLATED || kind==Kind.COMPLETED || kind==Kind.MAINTENANCE_CANCELLED;
        boolean validBefore=switch(kind) {
            case CREATED -> before==null;
            case CANCELLED, MAINTENANCE_CANCELLED -> "RESERVED".equals(before) || "CHECKED_IN".equals(before);
            case CHECKED_IN, VIOLATED -> "RESERVED".equals(before);
            case COMPLETED -> "CHECKED_IN".equals(before);
        };
        if(reservation<1 || now==null || system && actor!=null || !system && (actor==null || actor<1)
                || !validBefore)
            throw new IllegalArgumentException("预约审计状态或主体无效");
        String event="m1-seat:reservation:"+reservation+":"+kind.suffix;
        String requestId;
        if(trace==null || trace.isBlank()) requestId=UUID.randomUUID().toString();
        else {
            try {requestId=UUID.fromString(trace).toString();}
            catch(IllegalArgumentException e) {
                requestId=UUID.nameUUIDFromBytes(trace.getBytes(StandardCharsets.UTF_8)).toString();
            }
        }
        var after=new LinkedHashMap<String,Object>();
        after.put("status",kind.status); after.put("source","M1_SELF");
        if(kind==Kind.VIOLATED) after.put("reason","CHECKIN_TIMEOUT");
        if(kind==Kind.MAINTENANCE_CANCELLED) {
            after.put("source","M3_MAINTENANCE"); after.put("reason","ROOM_MAINTENANCE");
        }
        var payload=new LinkedHashMap<String,Object>();
        payload.put("eventId",event); payload.put("service","m1-seat");
        payload.put("actorType",system?"SYSTEM":"USER"); payload.put("actorId",actor);
        payload.put("action","SEAT_RESERVATION_"+kind.name());
        payload.put("resourceType","SEAT_RESERVATION"); payload.put("resourceId",Long.toString(reservation));
        payload.put("before",before==null?Map.of():Map.of("status",before)); payload.put("after",after);
        payload.put("occurredAt",now.toString()); payload.put("requestId",requestId);
        // 重复或无法保存的意图必须显式失败，并回滚业务事务。
        var tree=json.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(payload);
        if(system) tree.putNull("actorId");
        jdbc.update("INSERT INTO room_block_audit_outbox(event_id,payload,next_attempt_at,created_at) "
                +"VALUES (?,CAST(? AS jsonb),?,?)",event,tree.toString(),
                Timestamp.from(now),Timestamp.from(now));
    }
}
