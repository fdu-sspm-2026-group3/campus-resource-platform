package com.fudan.csp.m2room.infrastructure;

import com.fudan.csp.m2room.application.SubmissionCommand;
import com.fudan.csp.m2room.infrastructure.SubmissionReferenceClient.DurationConfig;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 只访问 M2 自有表；由应用服务决定流程有效性及事务边界。 */
@Repository
public class SubmissionRepository {
    private final JdbcTemplate jdbc;

    public SubmissionRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void lockIntent(long applicantId, String key) {
        // 新键尚无回执行，不能用 SELECT FOR UPDATE 锁空结果；事务锁覆盖跨实例首次并发。
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { },
                "m2:createRoomBooking:" + applicantId + ":" + key);
    }

    public List<Receipt> receipts(long applicantId, String key) {
        // 与 V2 唯一索引一致；保留软删除回执，不能重新执行已成功的意图。
        return jdbc.query("""
                SELECT idempotency_key, request_hash, http_status, response_body::text
                FROM booking_submission_receipt
                WHERE applicant_id = ? AND booking_submission_key_digest(idempotency_key) = booking_submission_key_digest(?)
                """, (rs, row) -> new Receipt(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4)),
                applicantId, key);
    }

    public List<FlowNode> activeFlow(long roomId, boolean lock) {
        return jdbc.query("""
                SELECT f.id, n.level, n.approver_user_id
                FROM approval_flow_version f JOIN approval_flow_node n ON n.flow_version_id = f.id
                WHERE f.room_id = ? AND f.is_active AND f.deleted_at IS NULL AND n.deleted_at IS NULL
                ORDER BY n.level
                """ + (lock ? " FOR SHARE OF f, n" : ""),
                (rs, row) -> new FlowNode(rs.getLong(1), rs.getInt(2), rs.getLong(3)), roomId);
    }

    public long insertBooking(SubmissionCommand command, DurationConfig config, long flowId, OffsetDateTime now) {
        return jdbc.queryForObject("""
                INSERT INTO room_booking (room_id, applicant_id, booking_date, time_from, time_to, purpose,
                    expected_attendees, contact_phone, status, current_level, approval_flow_version_id,
                    duration_config_key, duration_config_version, max_booking_minutes_at_submit, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_L1', 1, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, command.roomId(), command.applicantId(), command.date(), command.timeFrom(),
                command.timeTo(), command.purpose(), command.expectedAttendees(), command.contactPhone(),
                flowId, config.key(), config.version(), config.maxBookingMinutes(), now, now);
    }

    public void insertNode(long bookingId, long approverId, OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO approval_node (booking_id, level, approver_user_id, status, created_at, updated_at)
                VALUES (?, 1, ?, 'PENDING', ?, ?)
                """, bookingId, approverId, now, now);
    }

    public void insertSubmitted(long bookingId, long applicantId, String traceId, OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO approval_record (booking_id, action, actor_type, actor_id, to_status,
                    trace_id, occurred_at, created_at)
                VALUES (?, 'SUBMITTED', 'USER', ?, 'PENDING_L1', ?, ?, ?)
                """, bookingId, applicantId, traceId, now, now);
    }

    public void insertReceipt(SubmissionCommand command, String hash, long bookingId, String body, OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO booking_submission_receipt (applicant_id, idempotency_key, request_hash, booking_id,
                    http_status, response_body, created_at) VALUES (?, ?, ?, ?, 201, CAST(? AS jsonb), ?)
                """, command.applicantId(), command.idempotencyKey(), hash, bookingId, body, now);
    }

    public record Receipt(String key, String hash, int status, String body) { }
    public record FlowNode(long flowId, int level, long approverId) { }
}
