package com.fudan.csp.dnotify.application;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;
import com.fudan.csp.dnotify.domain.Recipient;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeliveryAddressService {
    private final JdbcTemplate jdbc;
    private final PreferenceService preferences;
    private final Clock clock;
    public DeliveryAddressService(JdbcTemplate jdbc, PreferenceService preferences, Clock clock) {
        this.jdbc = jdbc; this.preferences = preferences; this.clock = clock;
    }
    public record Address(
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
            String email) { }
    @Transactional(readOnly = true)
    public Address get() { return new Address(address(InboxService.user())); }
    @Transactional
    public Address put(String key, String email) {
        long user = InboxService.user();
        String value = normalize(email);
        if (key == null || key.isBlank() || key.length() > 128) throw invalid();
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, user);
        List<Address> receipts = jdbc.query("""
                SELECT email FROM notify_delivery_address_receipt WHERE user_id=? AND intent_key=?
                """, (rs, n) -> new Address(rs.getString(1)), user, key);
        if (!receipts.isEmpty()) {
            if (!java.util.Objects.equals(receipts.get(0).email(), value))
                throw new NotifyException(ErrorCode.IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY,
                        409, "相同请求键不能用于不同的通知地址");
            return receipts.get(0);
        }
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                INSERT INTO notify_delivery_address(user_id,email,updated_at) VALUES (?,?,?)
                ON CONFLICT(user_id) DO UPDATE SET email=EXCLUDED.email,updated_at=EXCLUDED.updated_at
                """, user, value, now);
        jdbc.update("""
                INSERT INTO notify_delivery_address_receipt(user_id,intent_key,email,created_at) VALUES (?,?,?,?)
                """, user, key, value, now);
        return new Address(value);
    }
    public List<Recipient> targets(Channel requested, List<Recipient> recipients) {
        if (requested != null && requested != Channel.AUTO) return recipients;
        return recipients.stream().map(recipient -> {
            if (recipient.email() != null && !recipient.email().isBlank()) return recipient;
            var order = preferences.order(recipient.userId());
            if (order.isEmpty() || order.get(0) != Channel.EMAIL) return recipient;
            return new Recipient(recipient.userId(), address(recipient.userId()), recipient.wechatOpenId());
        }).toList();
    }
    private String address(long user) {
        var rows = jdbc.query("SELECT email FROM notify_delivery_address WHERE user_id=?",
                (rs, n) -> new Address(rs.getString(1)), user);
        return rows.isEmpty() ? null : rows.get(0).email();
    }
    private static String normalize(String email) {
        if (email == null) return null;
        String value = email.strip();
        if (value.length() > 254 || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0
                || !value.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?\\.[A-Za-z]{2,63}"))
            throw invalid();
        return value;
    }
    private static NotifyException invalid() {
        return new NotifyException(ErrorCode.INVALID_ARGUMENT, 400, "请填写一个合法的本人邮箱，或清空地址");
    }
}
