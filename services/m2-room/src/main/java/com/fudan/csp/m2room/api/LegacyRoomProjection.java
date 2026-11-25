package com.fudan.csp.m2room.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.*;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** Output-only compatibility; never mutate persistent business state or first receipts. */
@RestControllerAdvice(basePackageClasses = RoomBookingController.class)
public class LegacyRoomProjection implements ResponseBodyAdvice<Object> {
    private final com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository bookings;
    public LegacyRoomProjection(com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository bookings) { this.bookings = bookings; }
    private static final Set<String> OLD_ACTIONS = Set.of("SUBMITTED", "APPROVED", "REJECTED", "EXPIRED", "CANCELLED");
    public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) { return true; }
    public Object beforeBodyWrite(Object value, MethodParameter method, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (!request.getURI().getPath().startsWith("/api/m2/v1/")) return value;
        if (value instanceof SecurityError e) {
            return new SecurityError(error(e.code()), e.message(), e.traceId(), e.details());
        }
        if (!(value instanceof JsonNode original)) return value;
        JsonNode body = original.deepCopy();
        if (body.has("records") && incompatibleTimeline(body)) {
            response.setStatusCode(org.springframework.http.HttpStatus.CONFLICT);
            ObjectNode conflict = (ObjectNode) body;
            JsonNode records = conflict.remove("records");
            conflict.remove("bookingId");
            conflict.put("code", "CONFLICT"); conflict.put("message", "完整事件需要v2时间线，全部记录保留在details");
            String trace = request instanceof ServletServerHttpRequest servlet
                    ? (String) servlet.getServletRequest().getAttribute("traceId") : null;
            conflict.put("traceId", trace == null ? java.util.UUID.randomUUID().toString() : trace);
            var details = conflict.putObject("details"); details.put("reason", "VERSION_UPGRADE_REQUIRED");
            details.put("path", request.getURI().getPath().replace("/v1/", "/v2/")); details.set("records", records);
            return conflict;
        }
        project(body);
        return body;
    }
    private boolean incompatibleTimeline(JsonNode body) {
        for (var record : body.path("records")) {
            if (!OLD_ACTIONS.contains(record.path("action").asText())
                    || incompatibleStatus(record.path("fromStatus").asText())
                    || incompatibleStatus(record.path("toStatus").asText())) return true;
        }
        return false;
    }
    private boolean incompatibleStatus(String value) {
        return "APPROVAL_PENDING_SYNC".equals(value) || value.startsWith("CANCEL_PENDING_L");
    }
    private void project(JsonNode body) {
        if (body.isArray()) { body.forEach(this::project); return; }
        if (!(body instanceof ObjectNode object)) return;
        String status = object.path("status").asText();
        int last = object.path("approvalChain").size();
        if ("APPROVAL_PENDING_SYNC".equals(status)) {
            if (last == 0 && object.has("bookingId")) last = bookings.projection(object.path("bookingId").asLong()).path("approvalChain").size();
            if (last == 0) last = object.path("currentLevel").asInt(1);
            object.put("status", "PENDING_L" + last);
            object.put("currentLevel", last); object.put("syncStatus", "PENDING");
            if (!object.path("approvalChain").isEmpty()) {
                ((ObjectNode) object.path("approvalChain").get(last - 1)).put("status", "PENDING");
            }
        } else if (status.startsWith("CANCEL_PENDING_L")) {
            object.put("status", "APPROVED"); object.remove("currentLevel");
        }
        object.remove("cancellationChain"); object.remove("ruleVersion");
        for (var node : object.path("approvalChain")) {
            if (node instanceof ObjectNode n) {
                if (n.has("assignedApproverId")) n.set("approverId", n.get("assignedApproverId"));
                n.remove("assignedApproverId"); n.remove("timeoutMinutes");
            }
        }
        if (object.has("code")) object.put("code", error(object.path("code").asText()));
        object.elements().forEachRemaining(this::project);
    }
    static String error(String code) {
        return switch (code) {
            case "APPROVAL_RULE_AMBIGUOUS" -> "APPROVAL_CHAIN_NOT_CONFIGURED";
            case "COMPENSATION_CAUSALITY_CONFLICT" -> "CONFLICT";
            default -> code;
        };
    }
}
