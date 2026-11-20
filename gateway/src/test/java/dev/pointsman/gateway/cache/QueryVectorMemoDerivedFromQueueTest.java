package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-THE-MEMO-COVERS-THE-QUEUE. The query-vector memo must hold at least as many entries as the
 * async store queue it serves, or a miss burst evicts memos before their stores drain and
 * re-embeds - the concurrent-store scenario the memo exists for. That coupling was a comment
 * beside a constant (1536 against a default queue of 1000): the queue was a property and the
 * memo was not, so raising the queue past the memo broke the invariant silently. The memo is
 * now derived from the same property, and this pin holds the RELATIONSHIP for any queue size
 * rather than the number.
 */
class QueryVectorMemoDerivedFromQueueTest {

    private static CacheProperties props() {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(100, 15), new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }

    private static SemanticCache cacheWithQueue(int asyncStoreQueue) {
        CacheProperties p = props();
        return new SemanticCache(List.<ContentEmbedder>of(new HashingTextEmbedder()),
                new InMemoryVectorIndex(), new CaffeineResponseStore(100, Duration.ofHours(1)),
                new AcceptingHitVerifier(),
                new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), p),
                true, p, asyncStoreQueue);
    }

    @Test
    @DisplayName("the memo is never smaller than the queue, at any queue size an operator configures")
    void theMemoIsAlwaysAtLeastTheQueue() {
        for (int queue : new int[] {1, 10, 1000, 1536, 4000, 20_000}) {
            assertThat(cacheWithQueue(queue).queryVectorMemoCapacity())
                    .as("queue %d", queue)
                    .isGreaterThan(queue);
        }
    }

    @Test
    @DisplayName("at the default queue the memo keeps the headroom the constant carried")
    void theDefaultKeepsTheOldHeadroom() {
        assertThat(cacheWithQueue(1000).queryVectorMemoCapacity()).isEqualTo(1500);
        assertThat(SemanticCache.memoCapacityFor(4000)).isEqualTo(6000);
    }
}
