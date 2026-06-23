package io.illg.gateway.tenancy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A per-key tokens-per-minute limiter using a fixed window.
 *
 * <p>Unlike requests, a call's token count is only known <em>after</em> the provider responds, so
 * enforcement is two-phase: {@link #withinLimit} is checked before routing (it rejects once the
 * current window has already reached the limit), and {@link #record} adds the consumed tokens after
 * the response — fed by {@link UsageRecorder}. The window is one minute from the first recorded
 * token. Like {@link RpmRateLimiter}, this is the single-instance implementation; a Redis-backed
 * counter is the multi-instance upgrade.
 */
@Component
public class TokenRateLimiter {

    private final Cache<UUID, AtomicLong> windows = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(1))
            .maximumSize(100_000)
            .build();

    /** Whether a new request is allowed: true unless this key has already used {@code limit} tokens. */
    public boolean withinLimit(UUID keyId, int limit) {
        AtomicLong used = windows.getIfPresent(keyId);
        return used == null || used.get() < limit;
    }

    /** Adds {@code tokens} consumed by a completed request to the current window. */
    public void record(UUID keyId, long tokens) {
        windows.get(keyId, k -> new AtomicLong(0)).addAndGet(tokens);
    }
}
