package com.fudan.csp.dnotify.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotifyException;
import com.fudan.csp.dnotify.infrastructure.NotifyMessageRepository;

@Service
public class DeliveryAttempts {
    private final JdbcTemplate jdbc;
    private final NotifyMessageRepository messages;
    public DeliveryAttempts(JdbcTemplate jdbc, NotifyMessageRepository messages) {
        this.jdbc = jdbc; this.messages = messages;
    }
    public record Attempt(int sequence, Channel channel, boolean success, String error, Instant attemptedAt) { }
    public void record(String id, Channel channel, boolean success, String error, Instant now) {
        // Callers hold either the message row lock or the unique durable claim.
        jdbc.update("""
                INSERT INTO notify_delivery_attempt(message_id,sequence,channel,success,error,attempted_at)
                SELECT ?,COALESCE(MAX(sequence),0)+1,?,?,?,? FROM notify_delivery_attempt WHERE message_id=?
                """, id, channel.name(), success, error, Timestamp.from(now), id);
    }
    @Transactional(readOnly = true)
    public List<Attempt> list(String id) {
        var entity = messages.findByMessageId(id).orElseThrow(() -> NotifyException.messageNotFound(id));
        NotifyActor.current().requireRead(entity.getSourceService(), entity.getRecipients());
        return jdbc.query("""
                SELECT sequence,channel,success,error,attempted_at FROM notify_delivery_attempt
                WHERE message_id=? ORDER BY sequence
                """, (rs, n) -> new Attempt(rs.getInt(1), Channel.valueOf(rs.getString(2)), rs.getBoolean(3),
                rs.getString(4), rs.getTimestamp(5).toInstant()), id);
    }
}
