package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.application.BookingFailure;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class BookingSubmissionRepository {
    public record Receipt(String hash, int status, JsonNode body) {}
    public record Flow(long versionId, int level, long approverId) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public BookingSubmissionRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc; this.json = json;
    }

    public void lock(long applicant, String key) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                "submission:" + applicant + ":" + key);
    }

    public Optional<Receipt> receipt(long applicant, String key) {
        return jdbc.query("SELECT idempotency_key,request_hash,http_status,response_body::text"
                        + " FROM booking_submission_receipt WHERE applicant_id=?"
                        + " AND booking_submission_key_digest(idempotency_key)=booking_submission_key_digest(?)",
                (rs, index) -> {
                    // An indexed digest collision must never return another request's receipt.
                    if (!key.equals(rs.getString("idempotency_key"))) throw BookingFailure.reused();
                    try {
                        return new Receipt(rs.getString("request_hash"), rs.getInt("http_status"),
                                json.readTree(rs.getString("response_body")));
                    } catch (JsonProcessingException invalid) { throw new IllegalStateException("Invalid stored receipt"); }
                }, applicant, key).stream().findFirst();
    }

    public Flow flow(long roomId) {
        var nodes = jdbc.query("SELECT v.id,n.level,n.approver_user_id FROM approval_flow_version v"
                        + " JOIN approval_flow_node n ON n.flow_version_id=v.id AND n.deleted_at IS NULL"
                        + " WHERE v.room_id=? AND v.is_active AND v.deleted_at IS NULL ORDER BY n.level",
                (rs, index) -> new Flow(rs.getLong("id"), rs.getInt("level"), rs.getLong("approver_user_id")), roomId);
        if (nodes.size() != 1 || nodes.get(0).level() != 1 || nodes.get(0).approverId() < 1) {
            throw BookingFailure.noFlow();
        }
        return nodes.get(0);
    }

    public static OffsetDateTime at(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
}
