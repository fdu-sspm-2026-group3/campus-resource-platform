package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository;
import com.fudan.csp.m2room.infrastructure.BookingWorkflowRepository.OperationReceipt;
import com.fudan.csp.m2room.infrastructure.IdentityAuthorizationClient;
import com.fudan.csp.m2room.infrastructure.SubmissionChecksClient;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class BookingWorkflowService {
    private final BookingApprovalWriter writer;
    private final BookingWritebackDispatcher dispatcher;
    private final BookingWorkflowRepository queries;
    private final IdentityAuthorizationClient identity;
    private final SubmissionChecksClient checks;
    private final ObjectMapper json;
    private final Clock clock;
    private final WorkflowNodes nodes;
    private final String serviceToken;

    public BookingWorkflowService(BookingApprovalWriter writer, BookingWritebackDispatcher dispatcher,
            BookingWorkflowRepository queries, IdentityAuthorizationClient identity,
            SubmissionChecksClient checks, ObjectMapper json, ObjectProvider<Clock> clocks, WorkflowNodes nodes,
            @org.springframework.beans.factory.annotation.Value("${csp.room.service-token:}") String serviceToken) {
        this.writer = writer; this.dispatcher = dispatcher; this.queries = queries; this.identity = identity;
        this.json = json; this.clock = clocks.getIfAvailable(Clock::systemUTC);
        this.checks = checks;
        this.nodes = nodes; this.serviceToken = serviceToken;
    }

    public OperationReceipt operate(long id, Jwt jwt, String action, String key, JsonNode body, String trace) {
        return operate(id, jwt, action, key, body, trace, false);
    }
    public OperationReceipt operate(long id, Jwt jwt, String action, String key, JsonNode body, String trace, boolean legacy) {
        if (id < 1 || key == null || key.isBlank() || !Set.of("approve", "reject", "cancel", "transfer", "takeover").contains(action)) {
            throw BookingFailure.invalid();
        }
        String permission = "takeover".equals(action) ? "IDENTITY_MANAGE"
                : "cancel".equals(action) ? "ROOM_BOOKING_SUBMIT" : "ROOM_BOOKING_APPROVE";
        if (!authorized(jwt, permission, trace)) {
            throw new BookingFailure(403, "FORBIDDEN_MISSING_PERMISSION", "没有处理申请的权限");
        }
        Long target = null;
        String opinion;
        if ("transfer".equals(action) || "takeover".equals(action)) {
            if (body == null || !body.isObject() || body.size() != 2 || !body.has("reason")
                    || !body.path("approverId").isIntegralNumber() || !body.path("approverId").canConvertToLong()
                    || body.path("approverId").asLong() < 1) throw BookingFailure.invalid();
            target = body.path("approverId").asLong();
            opinion = opinion("reject", json.createObjectNode().set("reason", body.path("reason")));
        } else opinion = opinion(action, body);
        var normalized = json.createObjectNode();
        if (opinion != null) normalized.put("opinion", opinion);
        if (target != null) normalized.put("approverId", target);
        String hash;
        try {
            hash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(normalized.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        long actor = Long.parseLong(jwt.getSubject());
        nodes.expire(id);
        if (target != null) ApprovalRulesService.require(identity.authorizeSubject(serviceToken, target, "ROOM_BOOKING_APPROVE", trace));
        if ("approve".equals(action)) {
            var check = writer.approvalCheck(id, actor, key, hash);
            if (check != null) checks.availability(check.roomId(), check.from(), check.to(), trace);
        }
        var applied = writer.apply(id, actor, action, key, hash, opinion, target, trace, legacy);
        if (applied.receipt().finalized()) return applied.receipt();
        // Only the creator attempts the first HTTP. A retry arriving during it preserves the accepted result.
        boolean sent = applied.created() && applied.outboxId() != null && dispatcher.initial(applied.outboxId());
        JsonNode response = sent ? queries.projection(id) : applied.receipt().body();
        boolean conflict = sent && "REJECTED".equals(response.path("status").asText());
        if (conflict) response = json.valueToTree(java.util.Map.of("code", "ROOM_TIME_CONFLICT",
                "message", "M1确认申请时段资源冲突", "traceId", trace,
                "details", java.util.Map.of("bookingId", id, "status", "REJECTED")));
        return queries.finalizeReceipt(applied.receipt(), sent ? conflict ? 409 : 200 : applied.receipt().status(), response, clock.instant());
    }

    public JsonNode detail(long id, Jwt jwt, String trace) {
        if (authorized(jwt, "IDENTITY_MANAGE", trace)) return queries.projection(id);
        return queries.detail(id, Long.parseLong(jwt.getSubject()), authorized(jwt, "ROOM_BOOKING_APPROVE", trace));
    }

    public JsonNode page(Jwt jwt, String trace, Long applicant, String status, Instant from, Instant to, int page, int size) {
        return page(jwt, trace, applicant, status, from, to, page, size, false);
    }
    public JsonNode page(Jwt jwt, String trace, Long applicant, String status, Instant from, Instant to, int page, int size, boolean legacy) {
        return page(jwt, trace, applicant, status, from, to, page, size, legacy, false);
    }
    public JsonNode page(Jwt jwt, String trace, Long applicant, String status, Instant from, Instant to,
            int page, int size, boolean legacy, boolean pendingForMe) {
        boolean allowed = authorized(jwt, "ROOM_BOOKING_APPROVE", trace);
        if (pendingForMe && !allowed) throw new BookingFailure(403, "FORBIDDEN_MISSING_PERMISSION", "当前账号没有审批权限");
        if (pendingForMe && legacy) throw BookingFailure.invalid();
        return queries.page(Long.parseLong(jwt.getSubject()), allowed,
                applicant, status, from, to, page, size, legacy, pendingForMe);
    }

    public JsonNode timeline(long id, Jwt jwt, String trace) {
        if (authorized(jwt, "IDENTITY_MANAGE", trace)) return queries.timelineForManager(id);
        return queries.timeline(id, Long.parseLong(jwt.getSubject()), authorized(jwt, "ROOM_BOOKING_APPROVE", trace));
    }

    private boolean authorized(Jwt jwt, String permission, String trace) {
        return switch (identity.authorize(jwt, permission, trace)) {
            case ALLOW -> true;
            case DENY -> false;
            case UNAUTHENTICATED -> throw new BookingFailure(401, "UNAUTHENTICATED", "登录身份已失效");
            case UNAVAILABLE -> throw BookingFailure.upstream();
        };
    }

    private String opinion(String action, JsonNode body) {
        if ("cancel".equals(action)) {
            if (body != null && (!body.isObject() || !body.isEmpty())) throw BookingFailure.invalid();
            return null;
        }
        String field = "reject".equals(action) ? "reason" : "opinion";
        if (body != null && (!body.isObject() || body.size() > 1 || body.size() == 1 && !body.has(field))) {
            throw BookingFailure.invalid();
        }
        JsonNode value = body == null ? null : body.get(field);
        if (value != null && !value.isTextual()) throw BookingFailure.invalid();
        String result = value == null ? null : value.textValue().strip();
        if ("reject".equals(action) && (result == null || result.codePointCount(0, result.length()) < 5)) {
            throw new BookingFailure(400, "REJECT_REASON_REQUIRED", "驳回理由至少五个字符");
        }
        return result;
    }
}
