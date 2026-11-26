package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.SubmissionReferenceClient.DurationConfig;
import com.fudan.csp.m2room.infrastructure.SubmissionRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** REQ-M2-002/003：只处理本地受理；调用方须先完成权限及必要的外部校验。 */
@Service
public class SubmissionTransactions {
    private final SubmissionRepository repository;
    private final ObjectMapper json;
    private final Clock clock;

    public SubmissionTransactions(SubmissionRepository repository, ObjectMapper json, ObjectProvider<Clock> clocks) {
        this.repository = repository;
        this.json = json;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    @Transactional(readOnly = true)
    public Optional<Result> replay(SubmissionCommand command) {
        return replay(command, command.fingerprint(json));
    }

    @Transactional(readOnly = true)
    public void requireConfiguredFlow(long roomId) { singleFlow(roomId, false); }

    @Transactional
    public Result create(SubmissionCommand command, DurationConfig config, String traceId) {
        String hash = command.fingerprint(json);
        repository.lockIntent(command.applicantId(), command.idempotencyKey());
        // 外部校验期间可能已有另一请求成功；拿锁后必须再次检查回执。
        var replay = replay(command, hash);
        if (replay.isPresent()) return replay.get();
        var flow = singleFlow(command.roomId(), true);
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        long bookingId = repository.insertBooking(command, config, flow.flowId(), now);
        repository.insertNode(bookingId, flow.approverId(), now);
        repository.insertSubmitted(bookingId, command.applicantId(), traceId, now);
        JsonNode body = response(command, bookingId, flow.approverId(), now);
        repository.insertReceipt(command, hash, bookingId, body.toString(), now);
        // 首次返回也从已保存回执构造，使 JSONB 往返后的数值表示与重放完全一致。
        return replay(command, hash).orElseThrow(() -> new IllegalStateException("申请回执未保存"));
    }

    private SubmissionRepository.FlowNode singleFlow(long roomId, boolean lock) {
        var nodes = repository.activeFlow(roomId, lock);
        if (nodes.size() != 1 || nodes.get(0).level() != 1) throw SubmissionConflictException.missingFlow();
        return nodes.get(0);
    }

    private Optional<Result> replay(SubmissionCommand command, String hash) {
        var receipts = repository.receipts(command.applicantId(), command.idempotencyKey());
        if (receipts.isEmpty()) return Optional.empty();
        var receipt = receipts.get(0);
        // 即使键摘要碰撞也不能把别人的首次结果返回给当前意图。
        if (!receipt.key().equals(command.idempotencyKey()) || !receipt.hash().equals(hash)) {
            throw SubmissionConflictException.differentBody();
        }
        try {
            return Optional.of(new Result(receipt.status(), json.readTree(receipt.body())));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("申请回执无法读取");
        }
    }

    private JsonNode response(SubmissionCommand command, long bookingId, long approverId, OffsetDateTime now) {
        var body = json.createObjectNode();
        body.put("bookingId", bookingId).put("roomId", command.roomId()).put("applicantId", command.applicantId());
        body.put("date", command.date().toString()).put("timeFrom", command.timeFrom().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                .put("timeTo", command.timeTo().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).put("purpose", command.purpose())
                .put("expectedAttendees", command.expectedAttendees()).put("status", "PENDING_L1")
                .put("currentLevel", 1).put("createdAt", now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        body.putArray("approvalChain").addObject().put("level", 1).put("approverId", approverId).put("status", "PENDING");
        // create 只在 M1 预校验成功后调用；此快照不代表占用或当前仍可用。
        body.putObject("conflictCheck").put("bookable", true).putArray("warnings");
        return body;
    }

    public record Result(int status, JsonNode body) { }
}
