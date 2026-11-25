package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import com.fudan.csp.dnotify.application.RetryPolicy;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RetryPolicyBoundaryTest {
    @Test void req_d_017_retryTimesFollowDeclaredBackoffAndStopAfterFiveRetries() {
        var policy = new RetryPolicy();
        var now = Instant.parse("2026-11-25T02:00:00Z");
        long[] seconds = {30, 120, 600, 1800, 7200};
        for (int attempt = 1; attempt <= seconds.length; attempt++) {
            assertThat(policy.nextAttempt(attempt, now)).as("failed attempt %s", attempt)
                    .isEqualTo(now.plusSeconds(seconds[attempt - 1]));
            assertThat(policy.shouldRetry(attempt)).as("failed attempt %s", attempt).isTrue();
        }
        assertThat(policy.nextAttempt(6, now)).isNull();
        assertThat(policy.shouldRetry(6)).isFalse();
        assertThat(policy.nextAttempt(7, now)).isNull();
        assertThat(policy.shouldRetry(7)).isFalse();
    }
}
