package io.illg.gateway.tenancy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A per-key requests-per-minute limiter using a fixed window.
 *
 * <p>Each key gets a counter in a Caffeine cache that expires one minute after its first increment;
 * the window therefore resets ~60 s after the first request in it. This is the dependency-free,
 * single-instance implementation; a Redis-backed sliding window (for multi-instance deployments) is
 * the documented upgrade behind the same call site.
 */
@Component
public class RpmRateLimiter {

    private final Cache<UUID, AtomicInteger> windows = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(1))
            .maximumSize(100_000)
            .build();

    /**
     * Registers one request against {@code keyId} and reports whether it is within {@code limit}.
     *
     * @return {@code true} if the request is allowed, {@code false} if it exceeds the limit
     */
    public boolean tryAcquire(UUID keyId, int limit) {
        AtomicInteger counter = windows.get(keyId, k -> new AtomicInteger(0));
        return counter.incrementAndGet() <= limit;
    }
}
