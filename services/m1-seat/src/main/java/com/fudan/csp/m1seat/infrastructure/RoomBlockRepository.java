package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.domain.RoomBlockCommands.*;
import com.fudan.csp.m1seat.domain.RoomBlockList;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RoomBlockRepository {
    public record Stored(long id,long roomId,Source source,String ref,Instant from,Instant to,String status) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public RoomBlockRepository(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }
    public void lockSource(Source source,String ref) {
        jdbc.execute("SET LOCAL lock_timeout='5s'");
        jdbc.query("SELECT pg_advisory_xact_lock(7103,hashtext(?))",r->{},source+"\n"+ref);
    }
    public String hash(Object command) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(command))); }
        catch(JsonProcessingException|NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public void requireNoRejectedClaim(String key, String hash) {
        var receipts = jdbc.query("SELECT request_hash,response::text FROM room_claim_conflict_receipt"
                + " WHERE idempotency_key=?", (rs, index) -> {
                    if (!hash.equals(rs.getString(1))) throw new SearchFailure(409,
                            "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY", "同一请求键不能用于不同内容");
                    return decode(rs.getString(2));
                }, key);
        if (!receipts.isEmpty()) throw new SearchFailure(409, "ROOM_TIME_CONFLICT", "原申请占用已被拒绝");
    }
    public Optional<JsonNode> replay(String operation,String key,String hash) {
        return jdbc.query("SELECT request_hash,response::text FROM room_block_operation WHERE operation=? AND idempotency_key=?",
                (r,n)->{
                    if(!r.getString(1).equals(hash)) throw new SearchFailure(409,"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY",
                            "同一请求键不能用于不同内容");
                    var result=(com.fasterxml.jackson.databind.node.ObjectNode)decode(r.getString(2));
                    result.put("alreadyApplied",true); return (JsonNode)result;
                },operation,key).stream().findFirst();
    }
    public Optional<Stored> find(Source source,String ref) {
        return jdbc.query("SELECT id,room_id,source,source_ref,time_from,time_to,status FROM room_block WHERE source=? AND source_ref=?",
                (r,n)->new Stored(r.getLong(1),r.getLong(2),Source.valueOf(r.getString(3)),r.getString(4),
                        instant(r.getTimestamp(5)),instant(r.getTimestamp(6)),r.getString(7)),source.name(),ref).stream().findFirst();
    }

    public RoomBlockList list(long roomId, Source source, RoomBlockList.Status status, int page, int size) {
        String where = " WHERE room_id = ?";
        List<Object> args = new ArrayList<>();
        args.add(roomId);
        if (source != null) {
            where += " AND source = ?";
            args.add(source.name());
        }
        if (status != null) {
            where += " AND status = ?";
            args.add(status.name());
        }
        long total = jdbc.queryForObject("SELECT count(*) FROM room_block" + where, Long.class, args.toArray());
        long offset = (long) page * size;
        if (offset >= total) {
            return new RoomBlockList(page, size, total, List.of());
        }

        args.add(size);
        args.add(offset);
        var items = jdbc.query("""
                SELECT id, room_id, source, source_ref, time_from, time_to, status, reason, created_at, released_at
                FROM room_block%s
                ORDER BY created_at DESC, id DESC
                LIMIT ? OFFSET ?
                """.formatted(where), (r, n) -> {
            String reason = r.getString("reason");
            return new RoomBlockList.Entry(r.getLong("id"), r.getLong("room_id"),
                    Source.valueOf(r.getString("source")), r.getString("source_ref"),
                    instant(r.getTimestamp("time_from")), instant(r.getTimestamp("time_to")),
                    RoomBlockList.Status.valueOf(r.getString("status")),
                    reason == null || reason.isBlank() ? "历史记录未填写原因" : reason,
                    instant(r.getTimestamp("created_at")), instant(r.getTimestamp("released_at")));
        }, args.toArray());
        return new RoomBlockList(page, size, total, items);
    }

    public long insert(Block q,String key,Instant now) {
        return jdbc.queryForObject("INSERT INTO room_block(room_id,source,source_ref,time_from,time_to,reason,idempotency_key,created_at) "
                +"VALUES (?,?,?,?,?,?,?,?) RETURNING id",Long.class,q.roomId(),q.source().name(),q.sourceRef(),
                timestamp(q.timeFrom()),timestamp(q.timeTo()),q.reason(),key,timestamp(now));
    }
    public void release(long id,Instant now) {
        jdbc.update("UPDATE room_block SET status='RELEASED',released_at=? WHERE id=? AND status='ACTIVE'",timestamp(now),id);
    }
    public void log(long seat,long room,String before,String after,Source source,String ref,String reason,String operator,Instant now) {
        jdbc.update("INSERT INTO seat_state_change_log(seat_id,room_id,from_status,to_status,source,source_ref,reason,operator,occurred_at) "
                +"VALUES (?,?,?,?,?,?,?,?,?)",seat,room,before,after,source.name(),ref,reason,operator,timestamp(now));
    }
    public JsonNode complete(String operation,String key,String hash,Map<String,Object> response,Instant now,String trace) {
        JsonNode result=json.valueToTree(response);
        jdbc.update("INSERT INTO room_block_operation(operation,idempotency_key,request_hash,response,created_at) VALUES (?,?,?,CAST(? AS jsonb),?)",
                operation,key,hash,result.toString(),timestamp(now));
        String event="m1-seat:room-block:"+response.get("blockId")+":"+operation;
        String requestId;
        try { requestId=UUID.fromString(trace).toString(); }
        catch(IllegalArgumentException e) { requestId=UUID.nameUUIDFromBytes(trace.getBytes(StandardCharsets.UTF_8)).toString(); }
        var audit=new LinkedHashMap<String,Object>();
        audit.put("eventId",event); audit.put("service","m1-seat"); audit.put("actorId",null); audit.put("actorType","SYSTEM");
        audit.put("action",operation.equals("block")?"ROOM_BLOCKED":"ROOM_BLOCK_RELEASED");
        audit.put("resourceType","ROOM_BLOCK"); audit.put("resourceId",String.valueOf(response.get("blockId")));
        audit.put("occurredAt",now.toString()); audit.put("requestId",requestId);
        audit.put("after",Map.of("roomId",response.get("roomId"),"status",response.get("status"),"traceId",trace));
        var payload=json.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(audit);
        payload.putNull("actorId");
        jdbc.update("INSERT INTO room_block_audit_outbox(event_id,payload,next_attempt_at,created_at) VALUES (?,CAST(? AS jsonb),?,?)",
                event,payload.toString(),timestamp(now),timestamp(now));
        return result;
    }
    private JsonNode decode(String value) {
        try { return json.readTree(value); } catch(JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    private static Instant instant(Timestamp t) { return t==null?null:t.toInstant(); }
    private static Timestamp timestamp(Instant t) { return t==null?null:Timestamp.from(t); }
}
