package com.fudan.csp.m2room.api;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import static org.assertj.core.api.Assertions.assertThat;

class ApprovalRulesTest extends CompleteWorkflowFixture {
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

    Map<String, Object> request() {
        return Map.of("roomId", 7, "date", "2026-11-26", "timeFrom", "2026-11-26T09:00:00+08:00",
                "timeTo", "2026-11-26T10:00:00+08:00", "purpose", "课程讨论", "expectedAttendees", 2, "contactPhone", "00000000000");
    }
}
