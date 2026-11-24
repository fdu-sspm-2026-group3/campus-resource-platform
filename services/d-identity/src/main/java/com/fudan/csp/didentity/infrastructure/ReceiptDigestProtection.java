package com.fudan.csp.didentity.infrastructure;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Upgrade legacy fingerprints atomically before the HTTP server accepts requests. */
@Component
@DependsOnDatabaseInitialization
public final class ReceiptDigestProtection {
    private final byte[] key;

    public ReceiptDigestProtection(JdbcTemplate jdbc, PlatformTransactionManager manager,
            @Value("${d-identity.receipts.key-file:}") String file,
            @Value("${d-identity.receipts.key-create-enabled:false}") boolean create,
            @Value("${d-identity.receipts.ephemeral-enabled:false}") boolean ephemeral) {
        key = new TransactionTemplate(manager).execute(transaction -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('identity-receipt-secret-v1',0))");
            var binding = jdbc.queryForList("SELECT key_fingerprint FROM receipt_secret_binding WHERE id=1", String.class);
            byte[] secret;
            if (file.isBlank()) {
                if (!ephemeral || !binding.isEmpty() || jdbc.queryForObject(
                        "SELECT count(*) FROM login_receipt", Long.class) != 0) throw invalid();
                secret = new byte[32];
                new SecureRandom().nextBytes(secret);
            } else {
                secret = ReceiptSecretFile.load(Path.of(file), create && binding.isEmpty());
                String fingerprint = keyFingerprint(secret);
                if (!binding.isEmpty()) {
                    if (!equal(binding.get(0), fingerprint)) throw invalid();
                } else {
                    if (jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE protection_version=1",
                            Long.class) != 0) throw invalid();
                    jdbc.update("INSERT INTO receipt_secret_binding(id,key_fingerprint) VALUES (1,?)", fingerprint);
                }
            }
            // Bound each batch while keeping the entire upgrade and binding in one transaction.
            while (true) {
                var rows = jdbc.queryForList("SELECT scope,idempotency_key,request_hash FROM login_receipt "
                        + "WHERE protection_version=0 LIMIT 500 FOR UPDATE");
                if (rows.isEmpty()) break;
                for (var row : rows) {
                    jdbc.update("UPDATE login_receipt SET request_hash=?,protection_version=1 "
                                    + "WHERE scope=? AND idempotency_key=? AND protection_version=0",
                            protect(secret, (String) row.get("scope"), (String) row.get("request_hash")),
                            row.get("scope"), row.get("idempotency_key"));
                }
            }
            return secret;
        });
    }

    public String protect(String scope, String rawDigest) { return protect(key, scope, rawDigest); }

    public boolean matches(String scope, String rawDigest, String stored, int version) {
        if (version != 1) throw invalid(); // Mixed old writers are an unsupported rollout.
        return equal(protect(scope, rawDigest), stored);
    }

    public static String keyFingerprint(byte[] key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
        } catch (Exception impossible) { throw invalid(); }
    }

    private static String protect(byte[] key, String scope, String rawDigest) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update("csp-identity-receipt-v1\0".getBytes(StandardCharsets.UTF_8));
            mac.update(scope.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return HexFormat.of().formatHex(mac.doFinal(rawDigest.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) { throw invalid(); }
    }

    private static boolean equal(String first, String second) {
        return MessageDigest.isEqual(first.getBytes(StandardCharsets.US_ASCII), second.getBytes(StandardCharsets.US_ASCII));
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("回执保护秘密与数据库绑定缺失或不匹配；必须恢复正确秘密");
    }
}
