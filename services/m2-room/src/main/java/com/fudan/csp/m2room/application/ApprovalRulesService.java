package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fudan.csp.m2room.infrastructure.IdentityAuthorizationClient;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2 .jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ApprovalRulesService {
    private static final String HISTORY = """
            SELECT v.id,v.is_active,v.created_at,r.actor_id,%s
            FROM (%s) v LEFT JOIN LATERAL (
                SELECT actor_id,response_body FROM approval_rule_receipt
                WHERE response_body->>'version'=v.id::text ORDER BY created_at,id LIMIT 1
            ) r ON true
            """;
    private record SavedRule(ObjectNode metadata, String receipt) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final IdentityAuthorizationClient identity;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final String token;
    public ApprovalRulesService(JdbcTemplate jdbc, ObjectMapper json, IdentityAuthorizationClient identity,
            org.springframework.transaction.PlatformTransactionManager manager, ObjectProvider<Clock> clocks,
            @Value("${csp.room.service-token:}") String token) {
        this.jdbc = jdbc; this.json = json; this.identity = identity; this.tx = new TransactionTemplate(manager);
        this.clock = clocks.getIfAvailable(Clock::systemUTC); this.token = token;
    }
    public JsonNode list(Jwt jwt, String trace) {
        require(identity.authorize(jwt, "IDENTITY_MANAGE", trace));
        var versions = jdbc.queryForList("SELECT id FROM approval_rule_version WHERE is_active AND deleted_at IS NULL", Long.class);
        return versions.isEmpty() ? json.valueToTree(java.util.Map.of("rules", List.of())) : response(versions.get(0));
    }
    public JsonNode versions(Jwt jwt, int page, int size, String trace) {
        require(identity.authorize(jwt, "IDENTITY_MANAGE", trace));
        if (page < 1 || size < 1 || size > 100) throw BookingFailure.invalid();
        return historyPage(page, size);
    }
    private JsonNode historyPage(int page, int size) {
        // 在同一快照读取页和总数，同时避免把权限 HTTP 调用包进数据库事务。
        var read = new TransactionTemplate(tx.getTransactionManager());
        read.setReadOnly(true);
        read.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return read.execute(state -> {
            long total = jdbc.queryForObject(
                    "SELECT count(*) FROM approval_rule_version WHERE deleted_at IS NULL", Long.class);
            var items = jdbc.query(HISTORY.formatted("NULL::text", """
                    SELECT id,is_active,created_at FROM approval_rule_version
                    WHERE deleted_at IS NULL ORDER BY id DESC LIMIT ? OFFSET ?
                    """) + " ORDER BY v.id DESC", this::saved, size, (long) (page - 1) * size);
            return json.valueToTree(java.util.Map.of("page", page, "pageSize", size, "total", total,
                    "items", items.stream().map(SavedRule::metadata).toList()));
        });
    }
    public JsonNode version(Jwt jwt, long version, String trace) {
        require(identity.authorize(jwt, "IDENTITY_MANAGE", trace));
        if (version < 1) throw BookingFailure.invalid();
        var saved = jdbc.query(HISTORY.formatted("r.response_body::text", """
                SELECT id,is_active,created_at FROM approval_rule_version WHERE deleted_at IS NULL AND id=?
                """), this::saved, version).stream().findFirst()
                .orElseThrow(() -> new BookingFailure(404, "RESOURCE_NOT_FOUND", "审批规则版本不存在"));
        var rules = saved.receipt() == null ? response(version) : parse(saved.receipt());
        return saved.metadata().set("rules", rules.path("rules"));
    }
    private SavedRule saved(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        var value = json.createObjectNode().put("version", row.getLong(1)).put("active", row.getBoolean(2))
                .put("savedAt", row.getTimestamp(3).toInstant().toString());
        long actor = row.getLong(4);
        if (!row.wasNull()) value.put("actorId", actor);
        return new SavedRule(value, row.getString(5));
    }
    public JsonNode configure(Jwt jwt, String key, JsonNode body, String trace) {
        require(identity.authorize(jwt, "IDENTITY_MANAGE", trace));
        if (key == null || key.isBlank()) throw BookingFailure.invalid();
        validate(body);
        long actor = Long.parseLong(jwt.getSubject());
        var prior = receipt(actor, key, body);
        if (prior != null) return prior;
        for (var rule : body.path("rules")) for (var node : rule.path("nodes")) {
            require(identity.authorizeSubject(token, node.path("approverId").asLong(), "ROOM_BOOKING_APPROVE", trace));
        }
        return tx.execute(status -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('approval-rules',0))");
            var replay = receipt(actor, key, body);
            if (replay != null) return replay;
            var at = BookingSubmissionRepository.at(clock.instant());
            jdbc.update("UPDATE approval_rule_version SET is_active=false WHERE is_active");
            long version = jdbc.queryForObject("INSERT INTO approval_rule_version(is_active,created_at) VALUES(?,?) RETURNING id",
                    Long.class, !body.path("rules").isEmpty(), at);
            for (var rule : body.path("rules")) {
                long id = jdbc.queryForObject("INSERT INTO approval_rule(version_id,room_type,purpose,min_minutes,max_minutes,priority,created_at)"
                                + " VALUES(?,?,?,?,?,?,?) RETURNING id", Long.class, version, rule.path("roomType").asText(),
                        rule.path("purpose").asText(), rule.path("minMinutes").asInt(), rule.path("maxMinutes").asInt(),
                        rule.path("priority").asInt(), at);
                int level = 0;
                for (var node : rule.path("nodes")) jdbc.update("INSERT INTO approval_rule_node(rule_id,level,approver_user_id,timeout_minutes,created_at)"
                        + " VALUES(?,?,?,?,?)", id, ++level, node.path("approverId").asLong(), node.path("timeoutMinutes").asInt(), at);
            }
            var result = response(version);
            jdbc.update("INSERT INTO approval_rule_receipt(actor_id,idempotency_key,request_body,response_body,created_at)"
                    + " VALUES(?,?,CAST(? AS jsonb),CAST(? AS jsonb),?)", actor, key, body.toString(), result.toString(), at);
            return result;
        });
    }
    private JsonNode receipt(long actor, String key, JsonNode body) {
        var rows = jdbc.query("SELECT idempotency_key,request_body::text,response_body::text FROM approval_rule_receipt"
                        + " WHERE actor_id=? AND booking_submission_key_digest(idempotency_key)=booking_submission_key_digest(?)",
                (rs, i) -> {
                    if (!key.equals(rs.getString(1)) || !parse(rs.getString(2)).equals(body)) throw BookingFailure.reused();
                    return parse(rs.getString(3));
                }, actor, key);
        return rows.isEmpty() ? null : rows.get(0);
    }
    private JsonNode response(long version) {
        var body = json.createObjectNode(); body.put("version", version);
        var rules = body.putArray("rules");
        jdbc.query("SELECT id,room_type,purpose,min_minutes,max_minutes,priority FROM approval_rule WHERE version_id=? ORDER BY id",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    var r = rules.addObject(); r.put("roomType", rs.getString(2)); r.put("purpose", rs.getString(3));
                    r.put("minMinutes", rs.getInt(4)); r.put("maxMinutes", rs.getInt(5)); r.put("priority", rs.getInt(6));
                    var nodes = r.putArray("nodes");
                    jdbc.query("SELECT approver_user_id,timeout_minutes FROM approval_rule_node WHERE rule_id=? ORDER BY level",
                            (org.springframework.jdbc.core.RowCallbackHandler) n -> nodes.addObject()
                                    .put("approverId", n.getLong(1)).put("timeoutMinutes", n.getInt(2)), rs.getLong(1));
                }, version);
        return body;
    }
    private void validate(JsonNode body) {
        fields(body, Set.of("rules"));
        var rules = body.path("rules");
        if (!rules.isArray() || rules.size() > 100) throw BookingFailure.invalid();
        for (var r : rules) {
            fields(r, Set.of("roomType", "purpose", "minMinutes", "maxMinutes", "priority", "nodes"));
            for (String field : List.of("roomType", "purpose")) if (!r.path(field).isTextual()
                    || r.path(field).asText().isBlank() || !r.path(field).asText().equals(r.path(field).asText().strip())) throw BookingFailure.invalid();
            for (String field : List.of("minMinutes", "maxMinutes", "priority")) if (!r.path(field).isIntegralNumber()
                    || !r.path(field).canConvertToInt()) throw BookingFailure.invalid();
            if (r.path("minMinutes").asInt() < 1 || r.path("maxMinutes").asInt() < r.path("minMinutes").asInt()
                    || !r.path("nodes").isArray() || r.path("nodes").size() < 1 || r.path("nodes").size() > 8) throw BookingFailure.invalid();
            for (var n : r.path("nodes")) {
                fields(n, Set.of("approverId", "timeoutMinutes"));
                if (!n.path("approverId").isIntegralNumber() || !n.path("approverId").canConvertToLong() || n.path("approverId").asLong() < 1
                        || !n.path("timeoutMinutes").isIntegralNumber() || !n.path("timeoutMinutes").canConvertToInt()
                        || n.path("timeoutMinutes").asInt() < 1 || n.path("timeoutMinutes").asInt() > 525600) throw BookingFailure.invalid();
            }
        }
    }
    private void fields(JsonNode n, Set<String> keys) {
        if (n == null || !n.isObject() || n.size() != keys.size()) throw BookingFailure.invalid();
        n.fieldNames().forEachRemaining(k -> { if (!keys.contains(k)) throw BookingFailure.invalid(); });
    }
    private JsonNode parse(String v) {
        try { return json.readTree(v); } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid rule receipt"); }
    }
    public static void require(IdentityAuthorizationClient.Decision decision) {
        switch (decision) {
            case ALLOW -> { }
            case DENY -> throw new BookingFailure(403, "FORBIDDEN_MISSING_PERMISSION", "缺少当前权限或目标审批资格");
            case UNAUTHENTICATED -> throw new BookingFailure(401, "UNAUTHENTICATED", "身份已失效");
            case UNAVAILABLE -> throw BookingFailure.upstream();
        }
    }
}
