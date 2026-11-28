package com.fudan.csp.m3ticket.infrastructure;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 工单评价的读写（{@code ticket_ratings}，限一次由 {@code uq_ratings_ticket} 保证）。
 *
 * <p>插入用 {@code ON CONFLICT (ticket_id) DO NOTHING RETURNING id}：
 * 并发两次评价时第二个请求拿到空结果，服务层据此返回
 * {@code 409 TICKET_ALREADY_RATED}，而不是把唯一约束异常变成 500。</p>
 */
@Repository
public class TicketRatingRepository {

    private final NamedParameterJdbcTemplate named;

    public TicketRatingRepository(NamedParameterJdbcTemplate named) {
        this.named = named;
    }

    /** 按幂等键回读已记录的评价，用于"同键重放返回首次结果"。 */
    public Optional<StoredRating> findByIdempotencyKey(String idempotencyKey) {
        RowMapper<StoredRating> mapper = (rs, index) -> new StoredRating(
                rs.getLong("ticket_id"),
                rs.getInt("score"),
                rs.getString("comment"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getString("request_fingerprint"),
                rs.getLong("rated_by"));
        List<StoredRating> rows = named.query(
                "SELECT ticket_id, score, comment, created_at, request_fingerprint, rated_by"
                        + " FROM ticket_ratings WHERE idempotency_key = :key",
                new MapSqlParameterSource("key", idempotencyKey), mapper);
        return rows.stream().findFirst();
    }
    /** 详情只读取评价值，不向调用方暴露幂等键和请求指纹。 */
    public Optional<StoredRating> findByTicket(long ticketId) {
        return named.query("SELECT ticket_id,score,comment,created_at,rated_by FROM ticket_ratings WHERE ticket_id=:id",
                new MapSqlParameterSource("id", ticketId), (rs, n) -> new StoredRating(
                    rs.getLong(1), rs.getInt(2), rs.getString(3),
                    rs.getObject(4, OffsetDateTime.class).toInstant(), null, rs.getLong(5))).stream().findFirst();
    }

    /**
     * 写入评价。
     *
     * @return 新行 ID；该工单已被评价过时为空
     */
    public Optional<Long> insert(long ticketId, long ratedBy, int score, String comment,
            String idempotencyKey, String fingerprint, Instant now) {
        List<Long> ids = named.query(
                "INSERT INTO ticket_ratings (ticket_id, score, comment, rated_by, created_at,"
                        + " idempotency_key, request_fingerprint)"
                        + " VALUES (:ticketId, :score, :comment, :ratedBy, :now, :key, :fingerprint)"
                        + " ON CONFLICT (ticket_id) DO NOTHING"
                        + " RETURNING id",
                new MapSqlParameterSource("ticketId", ticketId)
                        .addValue("score", score)
                        .addValue("comment", comment)
                        .addValue("ratedBy", ratedBy)
                        .addValue("key", idempotencyKey)
                        .addValue("fingerprint", fingerprint)
                        .addValue("now", now.atOffset(ZoneOffset.UTC)),
                (rs, index) -> rs.getLong(1));
        return ids.stream().findFirst();
    }

    /** 已落库的评价。 */
    public record StoredRating(long ticketId, int score, String comment, Instant createdAt,
            String requestFingerprint, long ratedBy) {
    }
}
