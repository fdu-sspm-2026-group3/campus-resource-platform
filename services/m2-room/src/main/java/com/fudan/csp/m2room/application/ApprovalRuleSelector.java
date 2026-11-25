package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class ApprovalRuleSelector {
    public record Node(int level, long approver, int timeout) {}
    public record Selection(Long ruleVersion, Long ruleId, Long legacyVersion, List<Node> nodes) {}
    private final JdbcTemplate jdbc;
    private final BookingSubmissionRepository legacy;
    private final int legacyTimeout;
    public ApprovalRuleSelector(JdbcTemplate jdbc, BookingSubmissionRepository legacy,
            @Value("${csp.room.legacy-timeout-minutes:1440}") int timeout) {
        this.jdbc = jdbc; this.legacy = legacy; this.legacyTimeout = timeout;
        if (timeout < 1 || timeout > 525600) throw new IllegalArgumentException("Invalid legacy timeout");
    }
    public Selection select(BookingRequest request, JsonNode room) {
        var active = jdbc.queryForList("SELECT id FROM approval_rule_version WHERE is_active AND deleted_at IS NULL", Long.class);
        if (active.isEmpty()) {
            var flow = legacy.flow(request.roomId());
            return new Selection(null, null, flow.versionId(), List.of(new Node(1, flow.approverId(), legacyTimeout)));
        }
        String type = room.path("type").asText();
        if (type.isBlank()) throw BookingFailure.upstream();
        long minutes = Duration.between(request.from(), request.to()).toMinutes();
        var matches = jdbc.queryForList("SELECT id,priority FROM approval_rule WHERE version_id=? AND deleted_at IS NULL"
                + " AND (room_type='ANY' OR room_type=?) AND (purpose='ANY' OR purpose=?)"
                + " AND min_minutes<=? AND max_minutes>=? ORDER BY priority DESC,id", active.get(0), type,
                request.purpose(), minutes, minutes);
        if (matches.isEmpty()) throw BookingFailure.noFlow();
        if (matches.size() > 1 && matches.get(0).get("priority").equals(matches.get(1).get("priority"))) {
            throw new BookingFailure(409, "APPROVAL_RULE_AMBIGUOUS", "最高优先级审批规则不唯一");
        }
        long rule = ((Number) matches.get(0).get("id")).longValue();
        var nodes = jdbc.query("SELECT level,approver_user_id,timeout_minutes FROM approval_rule_node"
                + " WHERE rule_id=? AND deleted_at IS NULL ORDER BY level",
                (rs, i) -> new Node(rs.getInt(1), rs.getLong(2), rs.getInt(3)), rule);
        if (nodes.isEmpty() || nodes.size() > 8) throw BookingFailure.noFlow();
        for (int i = 0; i < nodes.size(); i++) if (nodes.get(i).level() != i + 1) throw BookingFailure.noFlow();
        return new Selection(active.get(0), rule, null, nodes);
    }
}
