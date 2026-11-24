package com.fudan.csp.m2room.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

/** G2-15-T1a：成功提交后响应与持久化快照一致。 */
class RoomBookingSubmissionTest extends RoomBookingSubmissionFixture {
    @Test
    void req_m2_002_hourSubmissionPersistsApprovalAndConfigSnapshot() throws Exception {
        var response = submit(IDEMPOTENCY_KEY, 60, APPLICANT);
        JsonNode body = JSON.readTree(response.getBody());
        long bookingId = body.path("bookingId").asLong();
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(response.getStatusCode().value()).as("成功申请应返回 201").isEqualTo(201);
        softly.assertThat(response.getHeaders().getFirst("X-Request-Id")).isEqualTo(TRACE);
        softly.assertThat(bookingId).isPositive();
        softly.assertThat(body.path("roomId").asLong()).isEqualTo(ROOM);
        softly.assertThat(body.path("applicantId").asLong()).isEqualTo(APPLICANT);
        softly.assertThat(body.path("date").asText()).isEqualTo(FROM.toLocalDate().toString());
        softly.assertThat(body.path("purpose").asText()).isEqualTo("课程小组讨论");
        softly.assertThat(body.path("expectedAttendees").asInt()).isEqualTo(2);
        softly.assertThat(body.path("timeFrom").asText()).isNotBlank();
        softly.assertThat(body.path("timeTo").asText()).isNotBlank();
        softly.assertThat(body.path("createdAt").asText()).isNotBlank();
        softly.assertThat(body.path("status").asText()).isEqualTo("PENDING_L1");
        softly.assertThat(body.path("currentLevel").asInt()).isEqualTo(1);
        softly.assertThat(body.path("approvalChain").size()).isEqualTo(1);
        softly.assertThat(body.path("approvalChain").path(0).path("approverId").asLong()).isEqualTo(APPROVER);
        softly.assertThat(body.path("approvalChain").path(0).path("status").asText()).isEqualTo("PENDING");
        softly.assertThat(body.has("contactPhone")).isFalse();
        softly.assertThat(response.getBody()).doesNotContain("00000000000");
        softly.assertThat(jdbc.queryForList("SELECT id, room_id, applicant_id, status, current_level, "
                        + "approval_flow_version_id, duration_config_key, duration_config_version, "
                        + "max_booking_minutes_at_submit FROM room_booking"))
                .extracting("id", "room_id", "applicant_id", "status", "current_level", "approval_flow_version_id",
                        "duration_config_key", "duration_config_version", "max_booking_minutes_at_submit")
                .containsExactly(tuple(bookingId, ROOM, APPLICANT, "PENDING_L1", 1, flowId, CONFIG_KEY, 3L, 60));
        softly.assertThat(jdbc.queryForList("SELECT booking_date::text AS date, EXTRACT(EPOCH FROM time_from)::bigint AS from_epoch, "
                        + "EXTRACT(EPOCH FROM time_to)::bigint AS to_epoch, purpose, expected_attendees, "
                        + "contact_phone FROM room_booking"))
                .extracting("date", "from_epoch", "to_epoch", "purpose", "expected_attendees", "contact_phone")
                .containsExactly(tuple(FROM.toLocalDate().toString(), FROM.toEpochSecond(),
                        FROM.plusHours(1).toEpochSecond(), "课程小组讨论", 2, "00000000000"));
        softly.assertThat(jdbc.queryForList("SELECT booking_id, level, approver_user_id, status FROM approval_node"))
                .extracting("booking_id", "level", "approver_user_id", "status")
                .containsExactly(tuple(bookingId, 1, APPROVER, "PENDING"));
        softly.assertThat(jdbc.queryForList("SELECT booking_id, action, actor_type, actor_id, from_status, "
                        + "to_status, trace_id, EXTRACT(EPOCH FROM occurred_at)::bigint AS occurred_epoch FROM approval_record"))
                .extracting("booking_id", "action", "actor_type", "actor_id", "from_status", "to_status", "trace_id", "occurred_epoch")
                .containsExactly(tuple(bookingId, "SUBMITTED", "USER", APPLICANT, null, "PENDING_L1", TRACE,
                        CLOCK.instant().getEpochSecond()));
        softly.assertThat(jdbc.queryForList("SELECT applicant_id, idempotency_key, booking_id, http_status "
                        + "FROM booking_submission_receipt"))
                .extracting("applicant_id", "idempotency_key", "booking_id", "http_status")
                .containsExactly(tuple(APPLICANT, IDEMPOTENCY_KEY, bookingId, 201));
        softly.assertThat(jdbc.queryForList("SELECT response_body::jsonb = CAST(? AS jsonb) AS matches, "
                        + "request_hash ~ '^[0-9a-f]{64}$' AS valid_hash FROM booking_submission_receipt",
                        response.getBody()))
                .extracting("matches", "valid_hash").containsExactly(tuple(true, true));

        softly.assertThat(CALLS).filteredOn(call -> call.path().equals(IDENTITY + "/authorize"))
                .satisfiesExactly(call -> {
                    assertThat(call.method()).isEqualTo("POST");
                    assertThat(call.applicantCredential()).isTrue();
                    assertThat(call.body().path("subjectId").asLong()).isEqualTo(APPLICANT);
                    assertThat(call.body().path("permission").asText()).isEqualTo("ROOM_BOOKING_SUBMIT");
                });
        softly.assertThat(CALLS).filteredOn(call -> call.path().equals(ROOM_PATH))
                .satisfiesExactly(call -> assertThat(call.method()).isEqualTo("GET"));
        softly.assertThat(CALLS).filteredOn(call -> call.path().equals(IDENTITY + "/configs/" + CONFIG_KEY))
                .satisfiesExactly(call -> assertThat(call.method()).isEqualTo("GET"));
        softly.assertThat(CALLS).filteredOn(call -> call.path().equals(AVAILABILITY_PATH))
                .satisfiesExactly(call -> {
                    assertThat(call.method()).isEqualTo("GET");
                    assertThat(call.caller()).isEqualTo("m2-room");
                    assertThat(call.serviceCredential()).isTrue();
                    assertThat(call.query()).containsEntry("roomId", Long.toString(ROOM));
                    assertThat(OffsetDateTime.parse(call.query().get("from")).toInstant()).isEqualTo(FROM.toInstant());
                    assertThat(OffsetDateTime.parse(call.query().get("to")).toInstant()).isEqualTo(FROM.plusHours(1).toInstant());
                });
        softly.assertAll();
    }

}
