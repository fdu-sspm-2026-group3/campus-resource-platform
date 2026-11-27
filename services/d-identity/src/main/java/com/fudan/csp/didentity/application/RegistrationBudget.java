package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.ReceiptDigestProtection;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RegistrationBudget {
    private final JdbcTemplate jdbc;
    private final ReceiptDigestProtection protection;
    private final Clock clock;
    private final int sourceLimit, globalLimit, windowSeconds;

    public RegistrationBudget(JdbcTemplate jdbc, ReceiptDigestProtection protection, Clock clock,
            @Value("${d-identity.registration.source-limit:20}") int sourceLimit,
            @Value("${d-identity.registration.global-limit:100}") int globalLimit,
            @Value("${d-identity.registration.window-seconds:600}") int windowSeconds) {
        if(sourceLimit<1 || globalLimit<sourceLimit || windowSeconds<1)
            throw new IllegalArgumentException("注册限流配置无效");
        this.jdbc=jdbc; this.protection=protection; this.clock=clock;
        this.sourceLimit=sourceLimit; this.globalLimit=globalLimit; this.windowSeconds=windowSeconds;
    }

    // Commit counters even when the subsequent account transaction rejects the request.
    @Transactional(noRollbackFor=IdentityException.class)
    public void admit(String source) {
        long epoch=Math.floorDiv(clock.instant().getEpochSecond(),windowSeconds)*windowSeconds;
        var start=OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(epoch),ZoneOffset.UTC);
        long global=increment("global",start);
        if(global>globalLimit) throw limited();
        String bucket=protection.protect("registration/source",IdentityUserRepository.fingerprint(source));
        if(increment(bucket,start)>sourceLimit) throw limited();
        jdbc.update("DELETE FROM registration_budget WHERE window_start < ?",start.minusSeconds(windowSeconds));
    }

    private long increment(String bucket,OffsetDateTime start) {
        return jdbc.queryForObject("""
                INSERT INTO registration_budget(bucket,window_start,attempts) VALUES (?,?,1)
                ON CONFLICT(bucket) DO UPDATE SET window_start=EXCLUDED.window_start,
                attempts=CASE WHEN registration_budget.window_start=EXCLUDED.window_start
                    THEN registration_budget.attempts+1 ELSE 1 END RETURNING attempts
                """,Long.class,bucket,start);
    }

    private IdentityException limited() {
        return new IdentityException(429,"RATE_LIMITED","注册请求过于频繁，请稍后再试");
    }
}
