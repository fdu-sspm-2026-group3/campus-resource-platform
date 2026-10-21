package com.fudan.csp.dspace.config;

import java.time.Clock;
import java.time.Duration;
import org.springframework.cache.concurrent.ConcurrentMapCache;

final class JwksCache extends ConcurrentMapCache {
    private final Clock clock;
    private long expiresAt;
    JwksCache(Clock clock) { super("d-space-jwks", false); this.clock = clock; }
    @Override
    protected synchronized Object lookup(Object key) {
        if (clock.millis() >= expiresAt) super.clear();
        return super.lookup(key);
    }
    @Override
    public synchronized void put(Object key, Object value) {
        super.put(key, value);
        expiresAt = clock.millis() + Duration.ofMinutes(10).toMillis();
    }
}
