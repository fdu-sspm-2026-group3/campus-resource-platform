package com.fudan.csp.dnotify.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InboxService {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private static final String OWN = """
            FROM notify_message m LEFT JOIN notify_message_read r
              ON r.message_id=m.message_id AND r.user_id=?
            WHERE m.recipients @> jsonb_build_array(jsonb_build_object('userId', CAST(? AS bigint)))
              AND m.status IN ('SENT','FAILED')
            """;
    public InboxService(JdbcTemplate jdbc, Clock clock, com.fasterxml.jackson.databind.ObjectMapper json) {
        this.jdbc = jdbc; this.clock = clock; this.json=json;
    }
    public record Item(String messageId, String subject, String body, String status, String channel,
                       Instant createdAt, Instant readAt,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       NotificationTarget businessTarget) { }
    public record Page(List<Item> items, long total, long unreadCount, int page, int size) { }
    public record ReadReceipt(String messageId, Instant readAt) { }
    public static long user() {
        NotifyActor actor = NotifyActor.current();
        if (actor.service() != null) throw NotifyActor.forbidden();
        return actor.userId();
    }
    @Transactional(readOnly = true)
    public Page list(boolean unreadOnly, int page, int size) {
        long user = user();
        if (page < 0 || size < 1 || size > 100) throw invalid();
        String filter = unreadOnly ? " AND r.read_at IS NULL" : "";
        long total = jdbc.queryForObject("SELECT count(*) " + OWN + filter, Long.class, user, user);
        long unread = jdbc.queryForObject("SELECT count(*) " + OWN + " AND r.read_at IS NULL",
                Long.class, user, user);
        var items = jdbc.query("""
                SELECT m.message_id,m.subject_rendered,m.body_rendered,m.status,m.channel,m.created_at,r.read_at,
                       m.source_service,m.template_code,m.biz_key,m.variables::text
                """ + OWN + filter + " ORDER BY m.created_at DESC,m.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> new Item(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant(),
                        rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant(),
                        NotificationTarget.resolve(rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11),json)),
                user, user, size, (long) page * size);
        return new Page(items, total, unread, page, size);
    }
    @Transactional
    public ReadReceipt read(String messageId) {
        long user = user();
        if (messageId.length() > 64) throw invalid();
        int owned = jdbc.queryForObject("""
                SELECT count(*) FROM notify_message WHERE message_id=?
                  AND status IN ('SENT','FAILED')
                  AND recipients @> jsonb_build_array(jsonb_build_object('userId', CAST(? AS bigint)))
                """, Integer.class, messageId, user);
        if (owned == 0) throw new NotifyException(ErrorCode.RESOURCE_NOT_FOUND, 404, "本人通知不存在");
        jdbc.update("""
                INSERT INTO notify_message_read(message_id,user_id,read_at) VALUES (?,?,?)
                ON CONFLICT(message_id,user_id) DO NOTHING
                """, messageId, user, Timestamp.from(clock.instant()));
        Instant readAt = jdbc.queryForObject("""
                SELECT read_at FROM notify_message_read WHERE message_id=? AND user_id=?
                """, Timestamp.class, messageId, user).toInstant();
        return new ReadReceipt(messageId, readAt);
    }
    private static NotifyException invalid() {
        return new NotifyException(ErrorCode.INVALID_ARGUMENT, 400, "通知参数超出允许范围");
    }
}
