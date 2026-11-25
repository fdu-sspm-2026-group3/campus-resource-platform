package com.fudan.csp.didentity.infrastructure;

import com.fudan.csp.didentity.application.LoginModels.Credential;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** REQ-D-002：查询登录凭据与最小用户资料；口令哈希不进入日志或响应。 */
@Repository
public class IdentityUserRepository {

    private static final String FIND_BY_USERNAME = """
            SELECT id, username, display_name, department_id, enabled, password_hash
              FROM app_user
             WHERE username = ? AND deleted_at IS NULL
            """;

    private final JdbcTemplate jdbc;
    private final ReceiptDigestProtection protection;

    public IdentityUserRepository(JdbcTemplate jdbc, ReceiptDigestProtection protection) {
        this.protection = protection;
        this.jdbc = jdbc;
    }

    public Optional<Credential> findByUsername(String username) {
        return jdbc.query(FIND_BY_USERNAME, (rs, n) -> new Credential(
                rs.getLong("id"), rs.getString("username"), rs.getString("display_name"),
                rs.getObject("department_id", Long.class), rs.getBoolean("enabled"),
                rs.getString("password_hash")), username).stream().findFirst();
    }

    /** 当前用户查询只读取契约需要的列，不触及口令哈希。 */
    public Optional<UserProfile> findProfileById(long id) {
        return jdbc.query("""
                        SELECT id, username, display_name, department_id, enabled
                          FROM app_user
                         WHERE id = ? AND deleted_at IS NULL
                        """, (rs, n) -> new UserProfile(rs.getLong("id"), rs.getString("username"),
                rs.getString("display_name"), rs.getObject("department_id", Long.class), rs.getBoolean("enabled")),
                id).stream().findFirst();
    }

    public record UserProfile(long id, String username, String displayName, Long departmentId, boolean enabled) {}

    /** Service binding is independent of role names and remains revocable. */
    public Optional<String> findServiceCode(long userId) {
        return jdbc.query("""
                SELECT s.service_code FROM service_identity s
                  JOIN app_user u ON u.id=s.user_id
                 WHERE s.user_id=? AND s.deleted_at IS NULL
                   AND u.enabled=TRUE AND u.deleted_at IS NULL
                """, (rs,n)->rs.getString(1), userId).stream().findFirst();
    }

    // ---------------- 登录幂等回执 ----------------

    /** 回执查询结果：同键同体返回首次响应；同键异体由调用方转 409。 */
    public record Receipt(boolean sameRequest, String responseJson) {
    }

    public void lockReceipt(String scope, String key) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "login:" + scope + ":" + key);
    }

    public Optional<Receipt> findReceipt(String scope, String key, String requestHash) {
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

    /** 请求指纹：把同一幂等键下的不同请求体区分开，用于 409 判定。 */
    public static String fingerprint(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                digest.update((part == null ? "" : part).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
