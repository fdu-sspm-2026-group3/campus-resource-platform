package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.domain.ViolationBanPolicy.Restriction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ViolationReleaseRepository {
    public record Result(long userId,long triggerViolationId,Instant releasedAt,Instant previousSuspendedUntil) {}
    public record Receipt(Result result,String reason) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public ViolationReleaseRepository(JdbcTemplate jdbc,ObjectMapper json) {this.jdbc=jdbc; this.json=json;}

    public void lockIntent(long actor,String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(7107,hashtext(?))",row->{},actor+":"+key);
    }

    public Optional<Receipt> receipt(long actor,String key) {
        return jdbc.query("""
                SELECT user_id,trigger_violation_id,released_at,previous_suspended_until,reason
                FROM seat_violation_release WHERE actor_id=? AND idempotency_key=?
                """,(r,n)->new Receipt(new Result(r.getLong(1),r.getLong(2),r.getTimestamp(3).toInstant(),
                r.getTimestamp(4).toInstant()),r.getString(5)),actor,key).stream().findFirst();
    }

    public Result save(long user,long actor,String key,Restriction restriction,String reason,Instant now,String trace) {
        var released=PostgresTimeBounds.floor(now);
        var until=PostgresTimeBounds.floor(restriction.suspendedUntil());
        long id=jdbc.queryForObject("""
                INSERT INTO seat_violation_release(user_id,actor_id,idempotency_key,trigger_violation_id,
                    through_violation_id,reason,previous_suspended_until,released_at)
                VALUES (?,?,?,?,(SELECT max(id) FROM seat_violation WHERE user_id=?),?,?,?) RETURNING id
                """,Long.class,user,actor,key,restriction.triggerViolationId(),user,reason,until,released);
        String event="m1-seat:violation-release:"+id;
        UUID request;
        try {request=UUID.fromString(trace);}
        catch(IllegalArgumentException | NullPointerException invalid) {
            request=UUID.nameUUIDFromBytes((trace==null?event:trace).getBytes(StandardCharsets.UTF_8));
        }
        var payload=Map.of("eventId",event,"service","m1-seat","actorId",actor,"actorType","USER",
                "action","SEAT_VIOLATION_RESTRICTION_RELEASED","resourceType","SEAT_VIOLATION_RESTRICTION",
                "resourceId",Long.toString(user),"occurredAt",released.toInstant().toString(),
                "requestId",request.toString(),"before",Map.of("triggerViolationId",restriction.triggerViolationId(),
                        "suspendedUntil",until.toInstant().toString()));
        var audit=json.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(payload);
        audit.set("after",json.valueToTree(Map.of("restricted",false,"reason",reason)));
        jdbc.update("INSERT INTO room_block_audit_outbox(event_id,payload,next_attempt_at,created_at) VALUES (?,CAST(? AS jsonb),?,?)",
                event,audit.toString(),released,released);
        return new Result(user,restriction.triggerViolationId(),released.toInstant(),until.toInstant());
    }
}
