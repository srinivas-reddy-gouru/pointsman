package dev.pointsman.gateway.cache.store;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;

import java.time.Duration;
import java.util.Optional;

/**
 * In-process {@link ResponseStore} (Caffeine) — the default, paired with
 * {@link dev.pointsman.gateway.cache.index.InMemoryVectorIndex}. Correct for a single instance; not shared
 * across instances (which is fine, because the in-memory vector index isn't either).
 *
 * <p>The lifetime is uniform for all L2 entries, so it is fixed once at construction via
 * {@code expireAfterWrite}; the per-entry {@code ttl} passed to {@link #put} is honoured by the
 * Redis store and ignored here.
 */
public class CaffeineResponseStore implements ResponseStore {

    private final Cache<String, ChatCompletionResponse> cache;
    private final int maxSize;

    public CaffeineResponseStore(int maxSize, Duration ttl) {
        this.maxSize = maxSize;
        this.cache = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .build();
    }

    /** The bound this store was built with, so a configured size can be checked against what
     *  was honoured rather than trusted. */
    public int maxSize() {
        return maxSize;
    }

    @Override
    public void put(String id, ChatCompletionResponse response, Duration ttl) {
        cache.put(id, response);
    }

    @Override
    public Optional<ChatCompletionResponse> get(String id) {
        return Optional.ofNullable(cache.getIfPresent(id));
    }

    @Override
    public void refreshTtl(String id, Duration ttl) {
        // Caffeine's expiry is keyed on write time; re-inserting the same value resets it.
        ChatCompletionResponse current = cache.getIfPresent(id);
        if (current != null) {
            cache.put(id, current);
        }
    }

    @Override
    public void clear() {
        cache.invalidateAll();
    }
}
