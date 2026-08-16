package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.store.ResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the refresh-on-hit wiring in {@link SemanticCache}: an L2 hit slides the TTL of both the
 * matched vector and the response body when enabled, and touches neither when disabled. Recording
 * wrappers count the {@code refreshTtl} calls so the assertion is exact and deterministic.
 */
class SemanticCacheRefreshTest {

    /** {@link InMemoryVectorIndex} that counts TTL refreshes. */
    static final class RecordingIndex extends InMemoryVectorIndex {
        int refreshes = 0;
        @Override public void refreshTtl(String namespace, String id, Duration ttl) {
            refreshes++;
            super.refreshTtl(namespace, id, ttl);
        }
    }

    /** {@link CaffeineResponseStore} that counts TTL refreshes. */
    static final class RecordingStore implements ResponseStore {
        private final CaffeineResponseStore delegate = new CaffeineResponseStore(100, Duration.ofHours(1));
        int refreshes = 0;
        @Override public void put(String id, ChatCompletionResponse r, Duration ttl) { delegate.put(id, r, ttl); }
        @Override public Optional<ChatCompletionResponse> get(String id) { return delegate.get(id); }
        @Override public void refreshTtl(String id, Duration ttl) {
            refreshes++;
            delegate.refreshTtl(id, ttl);
        }
    }

    private static final List<ContentPart> PARTS =
            List.of(new ContentPart.TextPart("What is the capital of France?"));

    private SemanticCache cache(RecordingIndex index, RecordingStore store, boolean refreshOnHit) {
        CacheProperties props = props();
        return new SemanticCache(List.<ContentEmbedder>of(new HashingTextEmbedder()),
                index, store, new AcceptingHitVerifier(),
                new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props), refreshOnHit, props);
    }

    @Test
    void hitSlidesVectorAndBodyTtlWhenEnabled() {
        RecordingIndex index = new RecordingIndex();
        RecordingStore store = new RecordingStore();
        SemanticCache cache = cache(index, store, true);
        cache.store(PARTS, "_anon", "scope", resp("Paris."));

        assertThat(cache.lookup(PARTS, "_anon", "scope")).isPresent();

        assertThat(index.refreshes).isEqualTo(1); // matched vector refreshed
        assertThat(store.refreshes).isEqualTo(1); // response body refreshed in lockstep
    }

    @Test
    void hitRefreshesNothingWhenDisabled() {
        RecordingIndex index = new RecordingIndex();
        RecordingStore store = new RecordingStore();
        SemanticCache cache = cache(index, store, false);
        cache.store(PARTS, "_anon", "scope", resp("Paris."));

        assertThat(cache.lookup(PARTS, "_anon", "scope")).isPresent();

        assertThat(index.refreshes).isZero();
        assertThat(store.refreshes).isZero();
    }

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "m",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), null);
    }

    private static CacheProperties props() {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }
}
