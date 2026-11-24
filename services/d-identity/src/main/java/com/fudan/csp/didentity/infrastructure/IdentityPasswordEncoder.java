package com.fudan.csp.didentity.infrastructure;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/** ADR-0012: preserve every byte of long service credentials without changing legacy short hashes. */
public final class IdentityPasswordEncoder implements PasswordEncoder {
    private static final String PREFIX = "{csp-bcrypt-sha256-v1}";
    private static final byte[] DOMAIN =
            "campus-resource-platform:service-password:v1\0".getBytes(StandardCharsets.UTF_8);
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(10);

    @Override
    public String encode(CharSequence rawPassword) {
        byte[] bytes = rawPassword.toString().getBytes(StandardCharsets.UTF_8);
        return bytes.length <= 72 ? bcrypt.encode(rawPassword) : PREFIX + bcrypt.encode(prehash(bytes));
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        if (rawPassword == null || encodedPassword == null) return false;
        byte[] bytes = rawPassword.toString().getBytes(StandardCharsets.UTF_8);
        if (encodedPassword.startsWith(PREFIX)) {
            return bcrypt.matches(prehash(bytes), encodedPassword.substring(PREFIX.length()));
        }
        // Legacy unmarked hashes cannot distinguish long passwords sharing the first 72 bytes.
        return bytes.length <= 72 && bcrypt.matches(rawPassword, encodedPassword);
    }

    private String prehash(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(DOMAIN);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Required SHA-256 algorithm unavailable", e);
        }
    }
}
