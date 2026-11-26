package com.fudan.csp.dnotify.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.NotifyException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** All locks and writes participate in the caller's template transaction. */
@Component
public class TemplateWriteReceipts {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public TemplateWriteReceipts(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc; this.json = json;
    }

    public String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException("模板回执编码失败", error); }
    }

    public String fingerprint(Object command) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(encode(command).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException("SHA-256不可用", error); }
    }

    public void lock(String value) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", (rs, row) -> null, value);
    }

    public Optional<String> replay(long actor, String operation, String code, String key, String fingerprint) {
        if (key.isBlank() || key.length() > 128) {
            throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400, "模板幂等键须为1至128字符且非空白");
        }
        lock(encode(List.of("template-intent", actor, operation, code, key)));
        var rows = jdbc.queryForList("""
                SELECT request_fingerprint,response_json FROM notify_template_receipt
                WHERE actor_id=? AND operation=? AND template_code=? AND intent_key=?
                """, actor, operation, code, key);
        if (rows.isEmpty()) return Optional.empty();
        var receipt = rows.get(0);
        if (!fingerprint.equals(receipt.get("request_fingerprint"))) throw NotifyException.idempotencyConflict(key);
        return Optional.of((String) receipt.get("response_json"));
    }

    public void save(long actor, String operation, String code, String key,
                     String fingerprint, String response, Instant now) {
        jdbc.update("""
                INSERT INTO notify_template_receipt
                (actor_id,operation,template_code,intent_key,request_fingerprint,response_json,created_at)
                VALUES (?,?,?,?,?,?,?)
                """, actor, operation, code, key, fingerprint, response, Timestamp.from(now));
    }
}
