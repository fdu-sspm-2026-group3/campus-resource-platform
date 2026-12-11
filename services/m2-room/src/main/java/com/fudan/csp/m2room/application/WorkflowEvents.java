package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class WorkflowEvents {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public WorkflowEvents(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }
    public void record(long recordId, Instant now) {
        var r = jdbc.queryForMap("SELECT r.*,b.room_id,b.room_name_snapshot,b.applicant_id,b.time_from,b.time_to,b.current_level,b.status,"
                + "b.cancellation_round FROM approval_record r JOIN room_booking b ON b.id=r.booking_id WHERE r.id=?", recordId);
        long booking = ((Number) r.get("booking_id")).longValue();
        String key = "m2-room:record:" + recordId;
        var audit = json.createObjectNode();
        audit.put("eventId", key); audit.put("service", "m2-room"); audit.putPOJO("actorId", r.get("actor_id"));
        audit.put("actorType", (String) r.get("actor_type")); audit.put("action", "ROOM_BOOKING_" + r.get("action"));
        audit.put("resourceType", "ROOM_BOOKING"); audit.put("resourceId", "" + booking);
        audit.set("before", json.valueToTree(Collections.singletonMap("status", r.get("from_status"))));
        var after = audit.putObject("after"); after.put("status", (String) r.get("to_status"));
        after.set("details", parse(r.get("details").toString()));
        audit.put("occurredAt", instant(r.get("occurred_at")).toString());
        audit.put("requestId", (String) r.get("trace_id"));
        enqueue(booking, "AUDIT", key, audit, now);
        Set<Long> recipients = new LinkedHashSet<>();
        recipients.add(((Number) r.get("applicant_id")).longValue());
        if (r.get("current_level") != null) {
            String table = ((String) r.get("status")).startsWith("CANCEL_PENDING_L") ? "cancellation_node" : "approval_node";
            var ids = jdbc.queryForList("SELECT COALESCE(assigned_approver_id,approver_user_id) FROM " + table
                    + " WHERE booking_id=? AND status='PENDING' AND deleted_at IS NULL", Long.class, booking);
            recipients.addAll(ids);
        }
        for (long user : recipients) {
            String biz = key + ":user:" + user;
            var message = json.createObjectNode(); message.put("bizKey", biz);
            message.put("templateCode", "M2_WORKFLOW_EVENT"); message.put("channel", "AUTO");
            message.set("recipients", json.valueToTree(List.of(Map.of("userId", user))));
            var variables = new HashMap<>(Map.of("bookingId", "" + booking, "roomId", "" + r.get("room_id"),
                    "action", r.get("action").toString(), "status", r.get("to_status").toString(),
                    "level", r.get("current_level") == null ? "0" : r.get("current_level").toString(),
                    "timeFrom", instant(r.get("time_from")).toString(),
                    "timeTo", instant(r.get("time_to")).toString()));
            if (r.get("room_name_snapshot") instanceof String name && !name.isBlank()) variables.put("roomName", name);
            message.set("variables", json.valueToTree(variables));
            enqueue(booking, "NOTIFY", biz, message, now);
        }
    }
    private void enqueue(long booking, String channel, String key, JsonNode payload, Instant now) {
        var at = BookingSubmissionRepository.at(now);
        jdbc.update("INSERT INTO m2_event_outbox(booking_id,channel,event_key,payload,next_retry_at,created_at,updated_at)"
                + " VALUES(?,?,?,CAST(? AS jsonb),?,?,?) ON CONFLICT(event_key) DO NOTHING",
                booking, channel, key, payload.toString(), at, at, at);
    }
    private JsonNode parse(String s) {
        try { return json.readTree(s); } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid event details"); }
    }
    private Instant instant(Object value) {
        return value instanceof OffsetDateTime at ? at.toInstant() : ((java.sql.Timestamp) value).toInstant();
    }
}
