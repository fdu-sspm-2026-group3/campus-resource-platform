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

/** One local commit for the request, approver/config snapshots, timeline and first response. */
@Component
public class BookingSubmissionWriter {
    private final BookingSubmissionRepository repository;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public BookingSubmissionWriter(BookingSubmissionRepository repository, JdbcTemplate jdbc,
            ObjectMapper json, ObjectProvider<Clock> clocks) {
        this.repository = repository; this.jdbc = jdbc; this.json = json;
        clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    public Optional<Receipt> replay(long applicant, String key, String hash) {
        return repository.receipt(applicant, key).map(receipt -> requireSame(receipt, hash));
    }

    public void requireFlow(long roomId) { repository.flow(roomId); }

    @Transactional
    public Receipt create(long applicant, String key, String hash, BookingRequest request,
            DurationConfig config, String trace) {
        repository.lock(applicant, key);
        var prior = replay(applicant, key, hash);
        if (prior.isPresent()) return prior.get();
        // The transaction re-reads the flow rather than trusting a preflight snapshot.
        var flow = repository.flow(request.roomId());
        Instant now = clock.instant();
        var at = BookingSubmissionRepository.at(now);
        Long booking = jdbc.queryForObject("INSERT INTO room_booking"
                        + " (room_id,applicant_id,booking_date,time_from,time_to,purpose,expected_attendees,"
                        + " contact_phone,status,current_level,approval_flow_version_id,duration_config_key,"
                        + " duration_config_version,max_booking_minutes_at_submit,created_at,updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,'PENDING_L1',1,?,?,?,?,?,?) RETURNING id", Long.class,
                request.roomId(), applicant, request.date(), BookingSubmissionRepository.at(request.from()),
                BookingSubmissionRepository.at(request.to()), request.purpose(), request.expectedAttendees(),
                request.contactPhone(), flow.versionId(), config.key(), config.version(), config.minutes(), at, at);
        if (booking == null) throw new IllegalStateException("Missing booking id");
        jdbc.update("INSERT INTO approval_node(booking_id,level,approver_user_id,status,created_at,updated_at)"
                + " VALUES (?,1,?,'PENDING',?,?)", booking, flow.approverId(), at, at);
        jdbc.update("INSERT INTO approval_record(booking_id,level,action,actor_type,actor_id,from_status,"
                + " to_status,trace_id,occurred_at,created_at)"
                + " VALUES (?,1,'SUBMITTED','USER',?,NULL,'PENDING_L1',?,?,?)", booking, applicant, trace, at, at);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bookingId", booking); body.put("roomId", request.roomId()); body.put("applicantId", applicant);
        body.put("date", request.date()); body.put("timeFrom", request.from()); body.put("timeTo", request.to());
        body.put("purpose", request.purpose()); body.put("expectedAttendees", request.expectedAttendees());
        body.put("status", "PENDING_L1"); body.put("currentLevel", 1);
        body.put("approvalChain", List.of(Map.of("level", 1, "approverId", flow.approverId(), "status", "PENDING")));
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
