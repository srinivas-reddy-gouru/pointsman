package io.illg.gateway.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * L1 exact-match cache: an in-process Caffeine cache keyed by the composite fingerprint
 * (see {@link CacheKeys#composite}). Sub-millisecond; catches identical repeats and retries.
 *
 * <p>Bounded by {@code illg.cache.l1.max-size} (size eviction) and
 * {@code illg.cache.l1.ttl-minutes} (write expiry). Stats are recorded for the
 * {@code cache} actuator/metrics surface.
 */
@Component
public class ExactMatchCache {

    private final Cache<String, ChatCompletionResponse> cache;

    public ExactMatchCache(CacheProperties props) {
        this.cache = Caffeine.newBuilder()
                .maximumSize(props.l1().maxSize())
                .expireAfterWrite(Duration.ofMinutes(props.l1().ttlMinutes()))
                .recordStats()
                .build();
    }

    /** @return the cached response, or {@code null} on miss. */
    public ChatCompletionResponse get(String key) {
        return cache.getIfPresent(key);
    }

    public void put(String key, ChatCompletionResponse response) {
        cache.put(key, response);
    }

    /** Flush everything (used by the Week 2 invalidation API). */
    public void clear() {
        cache.invalidateAll();
    }

    /** Approximate entry count — for metrics/debugging. */
    public long size() {
        return cache.estimatedSize();
    }
}
