package com.fudan.csp.didentity.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * REQ-D-005：配置的读写与变更留痕。
 *
 * <p>值以 JSONB 存储，因此 string / number / boolean / object / array 都能原样往返。
 * version 单调递增，ETag 直接由它生成。</p>
 */
@Repository
public class ConfigRepository {

    /**
     * 前缀匹配用 LIKE 但必须先转义 % 和 _，否则调用方传 "%" 会命中全部——
     * 契约要求的是<b>字面前缀</b>匹配。反斜杠在 SQL 字符串里需写成 '\\'。
     */
    private static final String LIST_PREFIX = """
            SELECT config_key, config_value::text, version, updated_at, updated_by
              FROM system_config
             WHERE config_key LIKE ? ESCAPE '\\'
             ORDER BY config_key
            """;

    private final JdbcTemplate jdbc;
    private final ReceiptDigestProtection protection;
    private final ObjectMapper json;

    public ConfigRepository(JdbcTemplate jdbc, ObjectMapper json, ReceiptDigestProtection protection) {
        this.protection = protection;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 配置行；value 保持 JSON 文本，避免多重转换丢失类型。 */
    public record ConfigRow(String key, String valueJson, long version,
            java.time.OffsetDateTime updatedAt, Long updatedBy) {
    }

    public Optional<ConfigRow> find(String key) {
        return jdbc.query("SELECT config_key, config_value::text, version, updated_at, updated_by "
                        + "FROM system_config WHERE config_key = ?",
                (rs, n) -> new ConfigRow(rs.getString(1), rs.getString(2), rs.getLong(3),
                        rs.getObject(4, java.time.OffsetDateTime.class),
                        rs.getObject(5, Long.class)), key).stream().findFirst();
    }

    /** prefix 为空时返回全部可见配置；无匹配返回空列表（契约要求不是 404）。 */
    public List<ConfigRow> list(String prefix) {
        String escaped = (prefix == null ? "" : prefix)
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return jdbc.query(LIST_PREFIX, (rs, n) -> new ConfigRow(rs.getString(1), rs.getString(2),
                rs.getLong(3), rs.getObject(4, java.time.OffsetDateTime.class),
                rs.getObject(5, Long.class)), escaped + "%");
    }

    /**
     * 更新既有配置：写新值与新版本，并追加一行历史（旧值、新值、变更人、时间）。
     * 只更新已存在的键——本接口不负责创建配置项。
     *
     * <p>必须先在 {@code FOR UPDATE} 下读出旧值再改：PostgreSQL 的 RETURNING
     * 拿不到更新前的值，若先 UPDATE 再读，落进历史的"旧值"会变成新值。
     * 行锁同时让并发修改串行化，version 不会出现两个相同的值。</p>
     *
     * @return 更新后的行；键不存在时返回空
     */
    public Optional<ConfigRow> update(String key, String valueJson, long operatorId) {
        List<ConfigRow> before = jdbc.query("SELECT config_key, config_value::text, version, updated_at, updated_by "
                        + "FROM system_config WHERE config_key = ? FOR UPDATE",
                (rs, n) -> new ConfigRow(rs.getString(1), rs.getString(2), rs.getLong(3),
                        rs.getObject(4, java.time.OffsetDateTime.class),
                        rs.getObject(5, Long.class)), key);
        if (before.isEmpty()) {
            return Optional.empty();
        }
        ConfigRow previous = before.get(0);

        jdbc.update("UPDATE system_config SET config_value = CAST(? AS jsonb), version = version + 1, "
                        + "updated_at = CURRENT_TIMESTAMP, updated_by = ? WHERE config_key = ?",
                valueJson, operatorId, key);

        jdbc.update("INSERT INTO system_config_history(config_key, old_value, new_value, version, changed_by) "
                        + "VALUES (?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?)",
                key, previous.valueJson(), valueJson, previous.version() + 1, operatorId);

        return find(key);
    }

    /** The key lock protects absence; a row lock alone cannot serialize a missing row. */
    public Optional<ConfigRow> initialize(String key, String valueJson, long operatorId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "config-initialize:" + key);
        int inserted = jdbc.update("INSERT INTO system_config(config_key,config_value,version,updated_by) "
                        + "VALUES (?,CAST(? AS jsonb),1,?) ON CONFLICT (config_key) DO NOTHING",
                key, valueJson, operatorId);
        if (inserted == 0) {
            return Optional.empty();
        }
        jdbc.update("INSERT INTO system_config_history(config_key,old_value,new_value,version,changed_by) "
                        + "VALUES (?,NULL,CAST(? AS jsonb),1,?)", key, valueJson, operatorId);
        return find(key);
    }

    // ---------------- 幂等回执（与登录共用 login_receipt 的结构，scope 区分） ----------------

    public void lockReceipt(String scope, String key) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "config:" + scope + ":" + key);
    }

    public Optional<Receipt> receipt(String scope, String key, String requestHash) {
        return jdbc.query("SELECT request_hash, response::text, protection_version FROM login_receipt "
                        + "WHERE scope = ? AND idempotency_key = ?",
                (rs, n) -> new Receipt(protection.matches(scope, requestHash, rs.getString(1), rs.getInt(3)), rs.getString(2)),
                scope, key).stream().findFirst();
    }

    public void saveReceipt(String scope, String key, String requestHash, String responseJson) {
        jdbc.update("INSERT INTO login_receipt(scope, idempotency_key, request_hash, response, protection_version) "
                        + "VALUES (?,?,?,CAST(? AS jsonb),1) ON CONFLICT (scope, idempotency_key) DO NOTHING",
                scope, key, protection.protect(scope, requestHash), responseJson);
    }

    public record Receipt(boolean sameRequest, String responseJson) {
    }

    /** JSON 文本 → 树；回执里存的就是响应体，重放时原样返回。 */
    public JsonNode parse(String text) {
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("配置回执无法解析", e);
        }
    }
}
