package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.application.RateTicketService.RatingOutcome;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import java.time.OffsetDateTime;

/**
 * 评价响应（契约 {@code RatingResponse}）。
 *
 * <p>{@code rating.createdAt} 是首次评价时间：同键重放时仍然返回它，
 * 否则调用方会以为"又评了一次"。</p>
 */
public record RatingResponse(long ticketId, Rating rating, boolean alreadyProcessed) {

    static RatingResponse from(RatingOutcome outcome) {
        return new RatingResponse(outcome.ticketId(),
                new Rating(outcome.score(), outcome.comment(),
                        OffsetDateTime.ofInstant(outcome.createdAt(), TicketNoPolicy.BUSINESS_ZONE)),
                outcome.alreadyProcessed());
    }

    /** 契约 {@code Rating}。 */
    public record Rating(int score, String comment, OffsetDateTime createdAt) {
    }
}
