package com.fudan.csp.m2room.api;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import com.fudan.csp.m2room.application.ApprovalRuleSelector;
import com.fudan.csp.m2room.application.BookingRequest;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;

class ApprovalRulesTest extends CompleteWorkflowFixture {
    @Test void req_m2_003_historyPagesSavedSnapshotsAndRequiresCurrentManagementPermission() throws Exception {
        var first=rules("history-1",rule("ANY","ANY",1,60,240,5));
        var second=rules("history-2");
        long version=first.path("version").asLong();
        String path="/approval-rules/versions";
        var page=ok(call(path+"?pageSize=1",HttpMethod.GET,99,null,null),200);
        assertThat(page.path("total").asLong()).isEqualTo(2);
        assertThat(page.path("items").size()).isEqualTo(1);
        assertThat(page.path("items").get(0).path("version")).isEqualTo(second.path("version"));
        var previous=ok(call(path+"?pageSize=1&page=2",HttpMethod.GET,99,null,null),200);
        assertThat(previous.path("items").get(0).path("version").asLong()).isEqualTo(version);
        var saved=ok(call(path+"/"+version,HttpMethod.GET,99,null,null),200);
        assertThat(saved.path("rules")).isEqualTo(first.path("rules"));
        assertThat(saved.path("actorId").asLong()).isEqualTo(99);
        assertThat(saved.path("savedAt").asText()).isEqualTo(NOW.toString());
        assertThat(saved.path("active").asBoolean(true)).isFalse();
        error(call(path+"/9999999",HttpMethod.GET,99,null,null),404,"RESOURCE_NOT_FOUND");
        denyPermission="IDENTITY_MANAGE";
        error(call(path,HttpMethod.GET,10,null,null),403,"FORBIDDEN_MISSING_PERMISSION");
        error(call(path+"/"+version,HttpMethod.GET,10,null,null),403,"FORBIDDEN_MISSING_PERMISSION");
    }
    @Test void req_m2_003_priorityExactAnyAndFrozenMultiLevelSnapshot() throws Exception {
        var selected = rules("config", rule("ANY", "ANY", 1, 1, 240, 9),
                rule("CLASSROOM", "课程讨论", 10, 60, 60, 3, 7));
        long id = submit("snapshot");
        var b = detail(id);
        assertThat(b.path("ruleVersion").asLong()).isEqualTo(selected.path("version").asLong());
        assertThat(b.path("approvalChain").size()).isEqualTo(2);
        assertThat(b.path("approvalChain").get(0).path("timeoutMinutes").asInt()).isEqualTo(3);
        assertThat(b.path("approvalChain").get(0).path("deadlineAt").asText()).isEqualTo(NOW.plusSeconds(180).toString());
        assertThat(b.path("approvalChain").get(1).path("status").asText()).isEqualTo("NOT_STARTED");
        assertThat(b.path("approvalChain").get(1).path("deadlineAt").isNull()
                || b.path("approvalChain").get(1).path("deadlineAt").isMissingNode()).isTrue();
        rules("changed", rule("ANY", "ANY", 1, 1, 240, 30));
        assertThat(detail(id).path("approvalChain")).isEqualTo(b.path("approvalChain"));
    }

    @Test void req_m2_003_ambiguousAndNoMatchRefuseWithoutBusinessRows() throws Exception {
        rules("ambiguous", rule("ANY", "ANY", 1, 1, 240, 5), rule("CLASSROOM", "ANY", 1, 1, 240, 6));
        error(call("/room-bookings", HttpMethod.POST, 10, "amb", request()), 409, "APPROVAL_RULE_AMBIGUOUS");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_booking", Integer.class)).isZero();
        rules("no-match", rule("LAB", "ANY", 1, 1, 240, 5));
        error(call("/room-bookings", HttpMethod.POST, 10, "none", request()), 409, "APPROVAL_CHAIN_NOT_CONFIGURED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_submission_receipt", Integer.class)).isZero();
    }

    @Test void req_m2_003_configurationReplaysAndValidatesCurrentRealSubjects() throws Exception {
        Object r = rule("ANY", "ANY", 1, 1, 240, 5, 6);
        var first = rules("same", r);
        assertThat(rules("same", r)).isEqualTo(first);
        error(call("/approval-rules", HttpMethod.PUT, 99, "same", Map.of("rules", List.of(rule("ANY", "ANY", 2, 1, 240, 5)))),
                409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
        denyPermission = "IDENTITY_MANAGE";
        error(call("/approval-rules", HttpMethod.PUT, 99, "same", Map.of("rules", List.of(r))), 403, "FORBIDDEN_MISSING_PERMISSION");
        denyPermission = ""; denySubject = 21;
        error(call("/approval-rules", HttpMethod.PUT, 99, "denied", Map.of("rules", List.of(r))), 403, "FORBIDDEN_MISSING_PERMISSION");
        assertThat(AUTH).anySatisfy(a -> {
            assertThat(a.path("subjectId").asLong()).isEqualTo(21);
            assertThat(a.path("permission").asText()).isEqualTo("ROOM_BOOKING_APPROVE");
        });
    }

    @Test void req_m2_003_ruleNodeCountDurationAndPriorityAreStrict() throws Exception {
        for (Object r : List.of(rule("ANY", "ANY", 1, 1, 240), rule("ANY", "ANY", 1, 61, 60, 5),
                rule("ANY", "ANY", 1, 1, 240, 0), rule("ANY", "ANY", 1, 1, 240, 1,1,1,1,1,1,1,1,1))) {
            error(call("/approval-rules", HttpMethod.PUT, 99, UUID.randomUUID().toString(), Map.of("rules", List.of(r))),
                    400, "INVALID_ARGUMENT");
        }
    }

    @Test void req_m2_005_legacyTimeoutOneMinuteIsAcceptedAndSelected() throws Exception {
        assertLegacyTimeout(1);
    }

    @Test void req_m2_005_legacyTimeoutMaximumIsAcceptedAndSelected() throws Exception {
        assertLegacyTimeout(525600);
    }

    private void assertLegacyTimeout(int timeout) throws Exception {
        var selector = assertDoesNotThrow(() ->
                new ApprovalRuleSelector(jdbc, new BookingSubmissionRepository(jdbc, JSON), timeout));
        var selected = selector.select(BookingRequest.parse(JSON.valueToTree(request())),
                JSON.valueToTree(Map.of("roomId", 7, "type", "CLASSROOM")));
        assertThat(selected.nodes()).containsExactly(new ApprovalRuleSelector.Node(1, 20, timeout));
        assertThat(selected.legacyVersion()).isEqualTo(jdbc.queryForObject(
                "SELECT id FROM approval_flow_version WHERE room_id=7 AND is_active", Long.class));
        assertThat(selected.ruleId()).isNull();
        assertThat(selected.ruleVersion()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_booking", Integer.class)).isZero();
    }

    @Test void req_m2_003_eightLevelChainIsAcceptedAndSnapshotsEveryConfiguredNode() throws Exception {
        var configured = rules("eight-level", rule("CLASSROOM", "课程讨论", 1, 60, 60, 1,2,3,4,5,6,7,8));
        long id = submit("eight-level-booking");
        var booking = detail(id);
        assertThat(booking.path("ruleVersion").asLong()).isEqualTo(configured.path("version").asLong());
        assertThat(booking.path("currentLevel").asInt()).isEqualTo(1);
        assertThat(booking.path("status").asText()).isEqualTo("PENDING_L1");
        assertThat(booking.path("approvalChain")).hasSize(8);
        for (int i = 0; i < 8; i++) {
            var node = booking.path("approvalChain").get(i);
            assertThat(node.path("level").asInt()).isEqualTo(i + 1);
            assertThat(node.path("approverId").asLong()).isEqualTo(20 + i);
            assertThat(node.path("timeoutMinutes").asInt()).isEqualTo(i + 1);
            assertThat(node.path("status").asText()).isEqualTo(i == 0 ? "PENDING" : "NOT_STARTED");
        }
        assertThat(booking.path("approvalChain").get(0).path("deadlineAt").asText())
                .isEqualTo(NOW.plusSeconds(60).toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approval_node WHERE booking_id=?", Integer.class, id))
                .isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_submission_receipt", Integer.class)).isEqualTo(1);
    }

    @Test void req_m2_003_historicalLevelGapRejectsSubmissionWithoutReceiptOrWorkflowEffects() throws Exception {
        rules("three-level", rule("ANY", "ANY", 1, 60, 60, 1,2,3));
        // 历史软删除可能留下取值有效但不连续的节点链。
        jdbc.update("UPDATE approval_rule_node SET deleted_at=? WHERE level=2", java.sql.Timestamp.from(NOW));
        assertThat(jdbc.queryForList("SELECT level FROM approval_rule_node WHERE deleted_at IS NULL ORDER BY level",
                Integer.class)).containsExactly(1, 3);
        error(call("/room-bookings", HttpMethod.POST, 10, "gap-booking", request()),
                409, "APPROVAL_CHAIN_NOT_CONFIGURED");
        for (String table : List.of("room_booking", "approval_node", "approval_record", "booking_submission_receipt",
                "m2_writeback_outbox", "m2_event_outbox")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
        assertThat(WRITES).isEmpty();
    }

    Map<String, Object> request() {
        return Map.of("roomId", 7, "date", "2026-11-26", "timeFrom", "2026-11-26T09:00:00+08:00",
                "timeTo", "2026-11-26T10:00:00+08:00", "purpose", "课程讨论", "expectedAttendees", 2, "contactPhone", "00000000000");
    }
}
