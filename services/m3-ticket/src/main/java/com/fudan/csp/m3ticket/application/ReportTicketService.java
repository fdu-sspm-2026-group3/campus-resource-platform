package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.FaultCategory;
import com.fudan.csp.m3ticket.domain.ticket.IdempotencyConflictException;
import com.fudan.csp.m3ticket.domain.ticket.ReportTicketCommand;
import com.fudan.csp.m3ticket.domain.ticket.ReportedTicket;
import com.fudan.csp.m3ticket.domain.ticket.NotReporterException;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.infrastructure.TicketRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketRepository.StoredTicket;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 故障上报用例（REQ-M3-001）。
 *
 * <p>一个事务内完成三件事：取号、写工单、写首次 REPORT 流转日志。
 * 三者要么全成功要么全失败 —— 否则会出现"有工单但没有创建日志"的时间线缺口
 * （REQ-M3-009 要求按工单还原全部流转）。</p>
 *
 * <p>幂等（R-12）：同键同体返回首次结果且不产生副作用；同键不同体返回 409。
 * 幂等回执就是工单本身（见 {@code V2__ticket_report_idempotency.sql}）。</p>
 */
@Service
public class ReportTicketService {

    private final TicketRepository repository;
    private final RequestFingerprint fingerprints;
    private final Clock clock;
    private final TicketAuditService audit;

    public ReportTicketService(TicketRepository repository, RequestFingerprint fingerprints, Clock clock, TicketAuditService audit) {
        this.repository = repository;
        this.fingerprints = fingerprints;
        this.clock = clock;
        this.audit = audit;
    }

    @Transactional
    public ReportedTicket report(ReportTicketCommand command, String idempotencyKey, String rawBody) {
        String fingerprint = fingerprints.of(rawBody);

        Optional<StoredTicket> existing = repository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), command.reporterId(), fingerprint, idempotencyKey);
        }

        Instant now = clock.instant();
        String day = TicketNoPolicy.dayOf(now);
        String ticketNo = repository.nextTicketNo(day, "T" + day);
        Optional<Long> insertedId =
                repository.insert(command, ticketNo, idempotencyKey, fingerprint, now);

        if (insertedId.isEmpty()) {
            // 并发下另一个同键请求先落地：唯一索引让本次插入变成空操作，按其指纹判定重放或冲突
            StoredTicket row = repository.findByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("幂等键冲突但回读不到工单"));
            return replay(row, command.reporterId(), fingerprint, idempotencyKey);
        }

        long ticketId = insertedId.get();
        repository.insertReportTransition(ticketId, command.reporterId(), now);
        audit.transition(ticketId, "REPORT", now);
        StoredTicket persisted = repository.findByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("已写入工单但回读不到首次回执"));
        return new ReportedTicket(ticketId, ticketNo, TicketStatus.REPORTED, command.roomId(),
                command.seatId(), command.category(), persisted.createdAt(), false);
    }

    private ReportedTicket replay(StoredTicket row, long reporterId, String fingerprint, String idempotencyKey) {
        if (row.reporterId() != reporterId) {
            throw new NotReporterException(row.id(), reporterId);
        }
        if (!fingerprint.equals(row.requestFingerprint())) {
            throw new IdempotencyConflictException(idempotencyKey, row.ticketNo());
        }
        // Creation always persisted REPORTED; later workflow state must not change the first receipt.
        return new ReportedTicket(row.id(), row.ticketNo(), TicketStatus.REPORTED,
                row.roomId(), row.seatId(), FaultCategory.valueOf(row.category()),
                row.createdAt(), true);
    }
}
