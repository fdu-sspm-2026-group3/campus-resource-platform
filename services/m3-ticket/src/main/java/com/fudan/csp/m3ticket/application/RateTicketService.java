package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.IdempotencyConflictException;
import com.fudan.csp.m3ticket.domain.ticket.NotReporterException;
import com.fudan.csp.m3ticket.domain.ticket.RatingNotAllowedException;
import com.fudan.csp.m3ticket.domain.ticket.TicketAlreadyRatedException;
import com.fudan.csp.m3ticket.domain.ticket.TicketNotFoundException;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketRatingRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketWorkflowRepository.TicketRow;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 评价（REQ-M3-006，契约 {@code POST /tickets/{id}/rating}）。
 *
 * <p>三种"重复"必须分开处理，各自的码不同：</p>
 * <ul>
 *   <li><b>同键同体</b>：客户端超时重发 → 201 + {@code alreadyProcessed=true}，不写第二条</li>
 *   <li><b>同键改体</b>：同一个键换了分数或评论 → 409 {@code IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY}</li>
 *   <li><b>换键再评</b>：业务上不允许 → 409 {@code TICKET_ALREADY_RATED}</li>
 * </ul>
 *
 * <p>前两种靠 {@code ticket_ratings.idempotency_key} 判定，第三种靠
 * {@code uq_ratings_ticket}（V1）—— 两者都是数据库级约束，不依赖应用层"记得判"。</p>
 */
@Service
public class RateTicketService {

    private final TicketWorkflowRepository tickets;
    private final TicketRatingRepository ratings;
    private final TicketQueryRepository queries;
    private final TicketNotificationService notifications;
    private final RequestFingerprint fingerprints;
    private final Clock clock;
    private final TicketAuditService audit;

    public RateTicketService(TicketWorkflowRepository tickets, TicketRatingRepository ratings,
            TicketQueryRepository queries, TicketNotificationService notifications,
            RequestFingerprint fingerprints, Clock clock, TicketAuditService audit) {
        this.tickets = tickets;
        this.ratings = ratings;
        this.queries = queries;
        this.notifications = notifications;
        this.fingerprints = fingerprints;
        this.clock = clock;
        this.audit = audit;
    }

    /** @return 评价结果；{@code alreadyProcessed=true} 表示同键重放 */
    @Transactional
    public RatingOutcome rate(long ticketId, long operatorId, int score, String comment,
            String idempotencyKey, String rawBody) {
        String fingerprint = fingerprints.of(rawBody);

        Optional<TicketRatingRepository.StoredRating> recorded =
                ratings.findByIdempotencyKey(idempotencyKey);
        if (recorded.isPresent()) {
            return replay(recorded.get(), ticketId, operatorId, fingerprint, idempotencyKey);
        }

        TicketRow ticket = tickets.lockById(ticketId)
                .orElseThrow(() -> new TicketNotFoundException(ticketId));
        // A same-key caller may have committed while this request waited for the ticket row.
        recorded = ratings.findByIdempotencyKey(idempotencyKey);
        if (recorded.isPresent()) {
            return replay(recorded.get(), ticketId, operatorId, fingerprint, idempotencyKey);
        }
        if (ticket.reporterId() != operatorId) {
            throw new NotReporterException(ticketId, operatorId);
        }
        TicketStatus current = TicketStatus.valueOf(ticket.status());
        if (current != TicketStatus.ACCEPTED) {
            throw new RatingNotAllowedException(current);
        }

        Instant now = clock.instant();
        Optional<Long> inserted = ratings.insert(ticket.id(), operatorId, score, comment,
                idempotencyKey, fingerprint, now);
        if (inserted.isEmpty()) {
            // 并发：另一把键抢先写入了同一张工单的评价
            throw new TicketAlreadyRatedException(ticketId);
        }
        notifications.rated(ticketId, ticket.ticketNo(), score, operatorId);
        audit.rating(inserted.orElseThrow(), ticketId, operatorId, score, now);
        TicketRatingRepository.StoredRating persisted = ratings.findByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("已写入评价但回读不到首次回执"));
        return new RatingOutcome(ticketId, score, comment, persisted.createdAt(), false);
    }

    private RatingOutcome replay(TicketRatingRepository.StoredRating stored, long ticketId,
            long operatorId, String fingerprint, String key) {
        if (stored.ratedBy() != operatorId) throw new NotReporterException(ticketId, operatorId);
        if (!fingerprint.equals(stored.requestFingerprint()) || stored.ticketId() != ticketId) {
            throw new IdempotencyConflictException(key, ticketNo(ticketId));
        }
        return new RatingOutcome(stored.ticketId(), stored.score(), stored.comment(), stored.createdAt(), true);
    }

    private String ticketNo(long ticketId) {
        return queries.findDetail(ticketId).map(TicketQueryRepository.DetailRow::ticketNo).orElse("unknown");
    }

    /** 评价结果（契约 {@code RatingResponse} + 首次评价时间）。 */
    public record RatingOutcome(long ticketId, int score, String comment, Instant createdAt,
            boolean alreadyProcessed) {
    }
}
