package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.IdentityAuthorizationClient;
import com.fudan.csp.m2room.infrastructure.SubmissionChecksClient;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ApprovalFlowService {
    private final IdentityAuthorizationClient identity;
    private final SubmissionChecksClient checks;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Clock clock;
    private final String serviceToken;

    public ApprovalFlowService(IdentityAuthorizationClient identity, SubmissionChecksClient checks,
            JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager manager,
            ObjectMapper json, ObjectProvider<Clock> clocks, @Value("${csp.room.service-token:}") String serviceToken) {
        this.identity = identity; this.checks = checks; this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager); this.json = json;
        this.clock = clocks.getIfAvailable(Clock::systemUTC); this.serviceToken = serviceToken;
    }

    public JsonNode configure(long room, Jwt jwt, String key, JsonNode body, String trace) {
        require(identity.authorize(jwt, "IDENTITY_MANAGE", trace));
        if (room < 1 || key == null || key.isBlank() || body == null || !body.isObject() || body.size() != 1
                || !body.path("approverId").isIntegralNumber() || !body.path("approverId").canConvertToLong()
                || body.path("approverId").longValue() < 1) throw BookingFailure.invalid();
        long actor = Long.parseLong(jwt.getSubject()), approver = body.path("approverId").longValue();
        JsonNode prior = receipt(actor, room, key, approver);
        if (prior != null) return prior;
        checks.room(room, jwt.getTokenValue(), trace);
        require(identity.authorizeSubject(serviceToken, approver, "ROOM_BOOKING_APPROVE", trace));
        return transactions.execute(status -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "flow:" + room);
            JsonNode replay = receipt(actor, room, key, approver);
            if (replay != null) return replay;
            long version = jdbc.queryForObject("SELECT COALESCE(max(version_no),0)+1 FROM approval_flow_version WHERE room_id=?",
                    Long.class, room);
            jdbc.update("UPDATE approval_flow_version SET is_active=false WHERE room_id=? AND is_active", room);
            Long id = jdbc.queryForObject("INSERT INTO approval_flow_version(room_id,version_no,is_active)"
                    + " VALUES (?,?,true) RETURNING id", Long.class, room, version);
            jdbc.update("INSERT INTO approval_flow_node(flow_version_id,level,approver_user_id) VALUES (?,1,?)", id, approver);
            JsonNode response = json.valueToTree(Map.of("roomId", room, "version", version, "approverId", approver));
            jdbc.update("INSERT INTO approval_flow_receipt(actor_id,room_id,idempotency_key,approver_id,response_body,created_at)"
                            + " VALUES (?,?,?,?,CAST(? AS jsonb),?)",
                    actor, room, key, approver, response.toString(),
                    com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository.at(clock.instant()));
            return response;
        });
    }

    private JsonNode receipt(long actor, long room, String key, long approver) {
        List<JsonNode> rows = jdbc.query("SELECT idempotency_key,approver_id,response_body::text FROM approval_flow_receipt"
                        + " WHERE actor_id=? AND room_id=? AND booking_submission_key_digest(idempotency_key)=booking_submission_key_digest(?)",
                (rs, index) -> {
                    if (!key.equals(rs.getString("idempotency_key")) || approver != rs.getLong("approver_id")) {
                        throw BookingFailure.reused();
                    }
                    try { return json.readTree(rs.getString("response_body")); }
                    catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new IllegalStateException("Invalid flow receipt"); }
                }, actor, room, key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void require(IdentityAuthorizationClient.Decision decision) {
        switch (decision) {
            case ALLOW -> { }
            case DENY -> throw new BookingFailure(403, "FORBIDDEN_MISSING_PERMISSION", "没有配置资格或目标用户缺少审批权限");
            case UNAUTHENTICATED -> throw new BookingFailure(401, "UNAUTHENTICATED", "身份已失效");
            case UNAVAILABLE -> throw BookingFailure.upstream();
        }
    }
}
