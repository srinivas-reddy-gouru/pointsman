package dev.pointsman.gateway.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * L1 exact-match cache: an in-process Caffeine cache keyed by the composite fingerprint
 * (see {@link CacheKeys#composite}). Sub-millisecond; catches identical repeats and retries.
 *
 * <p>Bounded by {@code pointsman.cache.l1.max-size} (entry-equivalent bound), {@code pointsman.cache.l1.max-weight-bytes} and TTL.
 * Weight uses a configurable minimum and metadata overhead; it estimates payload rather than JVM heap.
 * The TTL is sliding when {@code pointsman.cache.refresh-on-hit} is true (expire-after-<em>access</em>:
 * a repeated identical request keeps the entry warm) and fixed otherwise (expire-after-write).
 * Stats are recorded for the {@code cache} actuator/metrics surface.
 */
@Component
public class ExactMatchCache {

    private final Cache<String, ChatCompletionResponse> cache;
    private final boolean refreshOnHit;
    private final CacheProperties.L1 limits;

    public ExactMatchCache(CacheProperties props,
                           @Value("${pointsman.cache.refresh-on-hit:true}") boolean refreshOnHit) {
        this.limits = props.l1();
        Duration ttl = Duration.ofMinutes(limits.ttlMinutes());
        Caffeine<Object, Object> builder = Caffeine.newBuilder()
                .maximumWeight(limits.effectiveMaxWeightBytes())
                .weigher((Object key, Object value) -> weight((String) key, (ChatCompletionResponse) value))
                .recordStats();
        this.refreshOnHit = refreshOnHit;
        this.cache = (refreshOnHit ? builder.expireAfterAccess(ttl) : builder.expireAfterWrite(ttl))
                .build();
    }

    /** Conservative UTF-16 payload estimate, not a measurement of JVM retained heap. */
    private int weight(String key, ChatCompletionResponse response) {
        long chars = key.length();
        if (response.choices() != null) for (var choice : response.choices()) {
            var m = choice.message();
            if (m == null) continue;
            if (m.content() != null) chars += m.content().length();
            if (m.reasoningContent() != null) chars += m.reasoningContent().length();
            if (m.toolCalls() != null) for (var call : m.toolCalls()) {
                if (call.function() != null && call.function().arguments() != null)
                    chars += call.function().arguments().length();
            }
            if (choice.logprobs() != null) chars += choice.logprobs().toString().length();
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(limits.minEntryWeightBytes(), limits.entryOverheadBytes() + chars * Character.BYTES));
    }

    /** Whether a hit extends the entry's life, for projections that must not restate the
     *  default. Held as a field only for that read - the Caffeine builder above consumes it. */
    public boolean refreshOnHit() {
        return refreshOnHit;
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
