package com.fudan.csp.dnotify.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PreferenceService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    public PreferenceService(JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc; this.json = json; this.clock = clock;
    }
    public record Preferences(List<Channel> channels) { }
    @Transactional(readOnly = true)
    public Preferences get() { return new Preferences(order(InboxService.user())); }
    public List<Channel> order(long user) {
        var rows = jdbc.queryForList("SELECT channels::text FROM notify_channel_preference WHERE user_id=?",
                String.class, user);
        return rows.isEmpty() ? List.of() : decode(rows.get(0));
    }
    @Transactional
    public Preferences put(String key, List<Channel> order) {
        long user = InboxService.user();
        if (key == null || key.isBlank() || key.length() > 128 || order == null || order.size() > 2
                || order.stream().anyMatch(c -> c != Channel.LOG && c != Channel.EMAIL)
                || order.stream().distinct().count() != order.size())
            throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400, "无效渠道偏好");
        // The per-user advisory lock also serializes different concurrent preference intents.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, user);
        var receipts = jdbc.queryForList("""
                SELECT channels::text FROM notify_preference_receipt WHERE user_id=? AND intent_key=?
                """, String.class, user, key);
        if (!receipts.isEmpty()) {
            List<Channel> saved = decode(receipts.get(0));
            if (!saved.equals(order)) throw NotifyException.idempotencyConflict(key);
            return new Preferences(saved);
        }
        String value;
        try { value = json.writeValueAsString(order); }
        catch (Exception e) { throw new IllegalStateException("渠道偏好编码失败"); }
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                INSERT INTO notify_channel_preference(user_id,channels,updated_at) VALUES (?,?::jsonb,?)
                ON CONFLICT(user_id) DO UPDATE SET channels=EXCLUDED.channels,updated_at=EXCLUDED.updated_at
                """, user, value, now);
        jdbc.update("""
                INSERT INTO notify_preference_receipt(user_id,intent_key,channels,created_at) VALUES (?,?,?::jsonb,?)
                """, user, key, value, now);
        return new Preferences(List.copyOf(order));
    }
    private List<Channel> decode(String value) {
        try { return json.readValue(value, new TypeReference<List<Channel>>() { }); }
        catch (Exception e) { throw new IllegalStateException("渠道偏好数据无效"); }
    }
}
