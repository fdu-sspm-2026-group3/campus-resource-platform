package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository.Receipt;
import com.fudan.csp.m2room.infrastructure.SubmissionChecksClient.DurationConfig;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 申请、审批和配置快照、时间线及首次响应在同一事务保存。 */
@Component
public class BookingSubmissionWriter {
    private final BookingSubmissionRepository repository;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final ApprovalRuleSelector selector;
    private final WorkflowEvents events;

    public BookingSubmissionWriter(BookingSubmissionRepository repository, JdbcTemplate jdbc,
            ObjectMapper json, ObjectProvider<Clock> clocks, ApprovalRuleSelector selector, WorkflowEvents events) {
        this.repository = repository; this.jdbc = jdbc; this.json = json;
        clock = clocks.getIfAvailable(Clock::systemUTC);
        this.selector = selector;
        this.events = events;
    }

    public Optional<Receipt> replay(long applicant, String key, String hash) {
        return repository.receipt(applicant, key).map(receipt -> requireSame(receipt, hash));
    }

    public void requireFlow(long roomId) { repository.flow(roomId); }

    @Transactional
    public Receipt create(long applicant, String key, String hash, BookingRequest request,
            DurationConfig config, JsonNode room, String trace) {
        repository.lock(applicant, key);
        var prior = replay(applicant, key, hash);
        if (prior.isPresent()) return prior.get();
        // 提交时重新读取规则，避免使用已过期的预检。
        var flow = selector.select(request, room);
        Instant now = clock.instant();
        var at = BookingSubmissionRepository.at(now);
        String roomName = room.path("name").asText("").strip();
        Long booking = jdbc.queryForObject("INSERT INTO room_booking"
                        + " (room_id,applicant_id,booking_date,time_from,time_to,purpose,expected_attendees,"
                        + " contact_phone,status,current_level,approval_flow_version_id,duration_config_key,"
                        + " duration_config_version,max_booking_minutes_at_submit,rule_version_id,rule_id,created_at,updated_at,room_name_snapshot)"
                        + " VALUES (?,?,?,?,?,?,?,?,'PENDING_L1',1,?,?,?,?,?,?,?,?,?) RETURNING id", Long.class,
                request.roomId(), applicant, request.date(), BookingSubmissionRepository.at(request.from()),
                BookingSubmissionRepository.at(request.to()), request.purpose(), request.expectedAttendees(),
                request.contactPhone(), flow.legacyVersion(), config.key(), config.version(), config.minutes(),
                flow.ruleVersion(), flow.ruleId(), at, at, roomName.isBlank() ? null : roomName);
        if (booking == null) throw new IllegalStateException("Missing booking id");
        for (var node : flow.nodes()) {
            jdbc.update("INSERT INTO approval_node(booking_id,level,approver_user_id,assigned_approver_id,timeout_minutes,"
                    + "status,deadline_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)",
                    booking, node.level(), node.approver(), node.approver(), node.timeout(),
                    node.level() == 1 ? "PENDING" : "NOT_STARTED",
                    node.level() == 1 ? BookingSubmissionRepository.at(now.plusSeconds(node.timeout() * 60L)) : null, at, at);
        }
        long record = jdbc.queryForObject("INSERT INTO approval_record(booking_id,level,action,actor_type,actor_id,from_status,"
                + " to_status,trace_id,occurred_at,created_at)"
                + " VALUES (?,1,'SUBMITTED','USER',?,NULL,'PENDING_L1',?,?,?) RETURNING id", Long.class, booking, applicant, trace, at, at);
        events.record(record, now);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bookingId", booking); body.put("roomId", request.roomId()); body.put("applicantId", applicant);
        body.put("date", request.date()); body.put("timeFrom", request.from()); body.put("timeTo", request.to());
        body.put("purpose", request.purpose()); body.put("expectedAttendees", request.expectedAttendees());
        body.put("status", "PENDING_L1"); body.put("currentLevel", 1);
        body.put("approvalChain", flow.nodes().stream().map(node -> {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("level", node.level()); n.put("approverId", node.approver()); n.put("assignedApproverId", node.approver());
            n.put("timeoutMinutes", node.timeout()); n.put("status", node.level() == 1 ? "PENDING" : "NOT_STARTED");
            if (node.level() == 1) n.put("deadlineAt", now.plusSeconds(node.timeout() * 60L));
            return n;
        }).toList());
        if (flow.ruleVersion() != null) body.put("ruleVersion", flow.ruleVersion());
        body.put("conflictCheck", Map.of("bookable", true, "warnings", List.of()));
        body.put("syncStatus", "NOT_REQUIRED"); body.put("createdAt", now);
        JsonNode response = json.valueToTree(body);
        jdbc.update("INSERT INTO booking_submission_receipt(applicant_id,idempotency_key,request_hash,"
                        + " booking_id,http_status,response_body,created_at) VALUES (?,?,?,?,201,CAST(? AS jsonb),?)",
                applicant, key, hash, booking, response.toString(), at);
        return new Receipt(hash, 201, response);
    }

    private Receipt requireSame(Receipt receipt, String hash) {
        if (!hash.equals(receipt.hash())) throw BookingFailure.reused();
        return receipt;
    }
}
