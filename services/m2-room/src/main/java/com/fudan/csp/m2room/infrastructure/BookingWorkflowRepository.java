package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fudan.csp.m2room.application.BookingFailure;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class BookingWorkflowRepository {
    public record Booking(long id, long applicant, String status, Integer level) {}
    public record OperationReceipt(long id, String hash, int status, JsonNode body, boolean finalized) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public BookingWorkflowRepository(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }

    public Booking lock(long id) {
        return jdbc.query("SELECT id,applicant_id,status,current_level FROM room_booking"
                        + " WHERE id=? AND deleted_at IS NULL FOR UPDATE",
                (rs, index) -> new Booking(rs.getLong("id"), rs.getLong("applicant_id"), rs.getString("status"),
                        rs.getObject("current_level", Integer.class)), id).stream().findFirst()
                .orElseThrow(() -> new BookingFailure(404, "RESOURCE_NOT_FOUND", "申请不存在"));
    }

    public boolean isApprover(long booking, long subject) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM approval_node"
                + " WHERE booking_id=? AND (approver_user_id=? OR assigned_approver_id=?) AND deleted_at IS NULL)"
                + " OR EXISTS(SELECT 1 FROM cancellation_node WHERE booking_id=? AND assigned_approver_id=? AND deleted_at IS NULL)",
                Boolean.class, booking, subject, subject, booking, subject));
    }

    public long currentApprover(long booking, int level) {
        return jdbc.queryForObject("SELECT approver_user_id FROM approval_node"
                + " WHERE booking_id=? AND level=? AND status='PENDING' AND deleted_at IS NULL",
                Long.class, booking, level);
    }

    public Optional<OperationReceipt> receipt(long actor, long booking, String operation, String key) {
        return jdbc.query("SELECT id,idempotency_key,request_hash,http_status,response_body::text,finalized"
                        + " FROM booking_operation_receipt WHERE actor_id=? AND booking_id=? AND operation=?"
                        + " AND booking_submission_key_digest(idempotency_key)=booking_submission_key_digest(?)",
                (rs, index) -> {
                    if (!key.equals(rs.getString("idempotency_key"))) throw BookingFailure.reused();
                    return new OperationReceipt(rs.getLong("id"), rs.getString("request_hash"), rs.getInt("http_status"),
                            parse(rs.getString("response_body")), rs.getBoolean("finalized"));
                }, actor, booking, operation, key).stream().findFirst();
    }

    public OperationReceipt saveReceipt(long actor, long booking, String operation, String key, String hash,
            int status, JsonNode body, boolean finalized, Instant now) {
        Long id = jdbc.queryForObject("INSERT INTO booking_operation_receipt"
                        + "(actor_id,booking_id,operation,idempotency_key,request_hash,http_status,response_body,"
                        + "finalized,created_at,updated_at) VALUES (?,?,?,?,?,?,CAST(? AS jsonb),?,?,?) RETURNING id",
                Long.class, actor, booking, operation, key, hash, status, body.toString(), finalized,
                BookingSubmissionRepository.at(now), BookingSubmissionRepository.at(now));
        return new OperationReceipt(id, hash, status, body, finalized);
    }

    @Transactional
    public OperationReceipt finalizeReceipt(OperationReceipt receipt, int status, JsonNode body, Instant now) {
        jdbc.update("UPDATE booking_operation_receipt SET finalized=true,http_status=?,response_body=CAST(? AS jsonb),"
                + " updated_at=? WHERE id=? AND NOT finalized", status, body.toString(),
                BookingSubmissionRepository.at(now), receipt.id());
        return jdbc.queryForObject("SELECT request_hash,http_status,response_body::text,finalized"
                        + " FROM booking_operation_receipt WHERE id=?",
                (rs, index) -> new OperationReceipt(receipt.id(), rs.getString("request_hash"), rs.getInt("http_status"),
                        parse(rs.getString("response_body")), rs.getBoolean("finalized")), receipt.id());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode detail(long id, long subject, boolean approverAllowed) {
        JsonNode body = projection(id);
        if (body.path("applicantId").asLong() != subject && !(approverAllowed && isApprover(id, subject))) {
            throw new BookingFailure(403, "FORBIDDEN_MISSING_PERMISSION", "没有查看该申请的权限");
        }
        return body;
    }

    /** 从不可变的首次提交回执构建查询，不返回联系方式。 */
    public ObjectNode projection(long id) {
        var rows = jdbc.query("SELECT r.response_body::text,b.status,b.current_level FROM room_booking b"
                        + " JOIN booking_submission_receipt r ON r.booking_id=b.id WHERE b.id=? AND b.deleted_at IS NULL",
                (rs, index) -> {
                    ObjectNode body = (ObjectNode) parse(rs.getString("response_body")).deepCopy();
                    body.put("status", rs.getString("status"));
                    Integer level = rs.getObject("current_level", Integer.class);
                    if (level == null) body.remove("currentLevel"); else body.put("currentLevel", level);
                    return body;
                }, id);
        if (rows.isEmpty()) throw new BookingFailure(404, "RESOURCE_NOT_FOUND", "申请不存在");
        var body = rows.get(0);
        var nodes = jdbc.query("SELECT level,approver_user_id,status,assigned_approver_id,timeout_minutes,deadline_at FROM approval_node"
                        + " WHERE booking_id=? AND deleted_at IS NULL ORDER BY level",
                (rs, index) -> {
                    ObjectNode n = json.createObjectNode();
                    n.put("level", rs.getInt("level")); n.put("approverId", rs.getLong("approver_user_id"));
                    n.put("status", rs.getString("status"));
                    if (rs.getObject("assigned_approver_id") != null) n.put("assignedApproverId", rs.getLong("assigned_approver_id"));
                    if (rs.getObject("timeout_minutes") != null) n.put("timeoutMinutes", rs.getInt("timeout_minutes"));
                    var deadline = rs.getObject("deadline_at", OffsetDateTime.class);
                    if (deadline != null) n.put("deadlineAt", deadline.toInstant().toString());
                    return n;
                }, id);
        body.set("approvalChain", json.valueToTree(nodes));
        var cancellation = jdbc.query("SELECT level,approver_user_id,assigned_approver_id,timeout_minutes,status,deadline_at"
                        + " FROM cancellation_node WHERE booking_id=? AND round=(SELECT cancellation_round FROM room_booking WHERE id=?)"
                        + " AND deleted_at IS NULL ORDER BY level",
                (rs, i) -> {
                    ObjectNode n = json.createObjectNode(); n.put("level", rs.getInt(1)); n.put("approverId", rs.getLong(2));
                    n.put("assignedApproverId", rs.getLong(3)); n.put("timeoutMinutes", rs.getInt(4)); n.put("status", rs.getString(5));
                    var d = rs.getObject(6, OffsetDateTime.class);
                    if (d != null) n.put("deadlineAt", d.toInstant().toString());
                    return n;
                }, id, id);
        body.set("cancellationChain", json.valueToTree(cancellation));
        var statuses = jdbc.queryForList("SELECT status FROM m2_writeback_outbox WHERE booking_id=? ORDER BY id", String.class, id);
        body.put("syncStatus", statuses.isEmpty() ? "NOT_REQUIRED" : statuses.contains("DEAD") ? "DEAD"
                : statuses.contains("PENDING") ? "PENDING" : "SYNCED");
        return body;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode page(long subject, boolean approverAllowed, Long applicant, String status, Instant from,
            Instant to, int page, int pageSize) {
        return page(subject, approverAllowed, applicant, status, from, to, page, pageSize, false);
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode page(long subject, boolean approverAllowed, Long applicant, String status, Instant from,
            Instant to, int page, int pageSize, boolean legacy) {
        return page(subject, approverAllowed, applicant, status, from, to, page, pageSize, legacy, false);
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode page(long subject, boolean approverAllowed, Long applicant, String status, Instant from,
            Instant to, int page, int pageSize, boolean legacy, boolean pendingForMe) {
        if (page < 1 || pageSize < 1 || pageSize > 100 || applicant != null && applicant < 1
                || from != null && to != null && !from.isBefore(to)
                || status != null && !status.matches("PENDING_L[1-9][0-9]*|CANCEL_PENDING_L[1-8]|APPROVAL_PENDING_SYNC|APPROVED|REJECTED|EXPIRED|CANCELLED")) {
            throw BookingFailure.invalid();
        }
        if (legacy && status != null && !status.matches("PENDING_L[1-9][0-9]*|APPROVED|REJECTED|EXPIRED|CANCELLED")) {
            throw BookingFailure.invalid();
        }
        String sql = " FROM room_booking b WHERE b.deleted_at IS NULL AND (b.applicant_id=?"
                + (approverAllowed ? " OR EXISTS(SELECT 1 FROM approval_node n WHERE n.booking_id=b.id"
                + " AND (n.approver_user_id=? OR n.assigned_approver_id=?) AND n.deleted_at IS NULL)"
                + " OR EXISTS(SELECT 1 FROM cancellation_node c WHERE c.booking_id=b.id"
                + " AND c.assigned_approver_id=? AND c.deleted_at IS NULL)" : "") + ")";
        List<Object> args = new ArrayList<>(); args.add(subject);
        if (approverAllowed) { args.add(subject); args.add(subject); args.add(subject); }
        if (pendingForMe) {
            sql += " AND ((b.status LIKE 'PENDING_L%' AND EXISTS(SELECT 1 FROM approval_node n"
                    + " WHERE n.booking_id=b.id AND n.level=b.current_level AND n.status='PENDING'"
                    + " AND COALESCE(n.assigned_approver_id,n.approver_user_id)=? AND n.deleted_at IS NULL))"
                    + " OR (b.status LIKE 'CANCEL_PENDING_L%' AND EXISTS(SELECT 1 FROM cancellation_node c"
                    + " WHERE c.booking_id=b.id AND c.round=b.cancellation_round AND c.level=b.current_level"
                    + " AND c.status='PENDING' AND c.assigned_approver_id=? AND c.deleted_at IS NULL)))";
            args.add(subject); args.add(subject);
        }
        if (applicant != null) { sql += " AND b.applicant_id=?"; args.add(applicant); }
        if (status != null) {
            String expression = legacy ? "CASE WHEN b.status='APPROVAL_PENDING_SYNC' THEN 'PENDING_L' ||"
                    + " (SELECT max(n.level) FROM approval_node n WHERE n.booking_id=b.id AND n.deleted_at IS NULL)"
                    + " WHEN b.status LIKE 'CANCEL_PENDING_L%' THEN 'APPROVED' ELSE b.status END" : "b.status";
            sql += " AND (" + expression + ")=?"; args.add(status);
        }
        if (from != null) { sql += " AND b.time_from>=?"; args.add(BookingSubmissionRepository.at(from)); }
        if (to != null) { sql += " AND b.time_from<?"; args.add(BookingSubmissionRepository.at(to)); }
        Long total = jdbc.queryForObject("SELECT count(*)" + sql, Long.class, args.toArray());
        args.add(pageSize); args.add(((long) page - 1) * pageSize);
        var ids = jdbc.queryForList("SELECT b.id" + sql + " ORDER BY b.created_at DESC,b.id DESC LIMIT ? OFFSET ?",
                Long.class, args.toArray());
        return json.valueToTree(Map.of("items", ids.stream().map(this::projection).toList(),
                "total", total, "page", page, "pageSize", pageSize));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode timeline(long id, long subject, boolean approverAllowed) {
        detail(id, subject, approverAllowed);
        return timelineForManager(id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode timelineForManager(long id) {
        projection(id);
        var records = jdbc.query("SELECT id,action,actor_type,actor_id,level,opinion,from_status,to_status,occurred_at,details::text"
                        + " FROM approval_record WHERE booking_id=? AND deleted_at IS NULL ORDER BY occurred_at,id",
                (rs, index) -> {
                    ObjectNode row = json.createObjectNode();
                    row.put("id", rs.getLong("id")); row.put("action", rs.getString("action"));
                    row.put("actorType", rs.getString("actor_type")); row.putPOJO("actorId", rs.getObject("actor_id"));
                    row.putPOJO("level", rs.getObject("level")); row.put("fromStatus", rs.getString("from_status"));
                    row.put("toStatus", rs.getString("to_status"));
                    if (rs.getString("opinion") != null) row.put("opinion", rs.getString("opinion"));
                    row.put("occurredAt", rs.getObject("occurred_at", OffsetDateTime.class).toInstant().toString());
                    row.set("details", parse(rs.getString("details")));
                    return row;
                }, id);
        return json.valueToTree(Map.of("bookingId", id, "records", records));
    }

    private JsonNode parse(String value) {
        try { return json.readTree(value); }
        catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new IllegalStateException("持久化回执无法解析"); }
    }
}
