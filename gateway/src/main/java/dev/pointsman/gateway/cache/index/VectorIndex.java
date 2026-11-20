package dev.pointsman.gateway.cache.index;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Minimal vector-store SPI for the L2 semantic cache: namespaced upsert + KNN query + scoped delete.
 *
 * <p>This is deliberately a <em>small, stable</em> seam owned by us rather than Spring AI's
 * {@code VectorStore} directly — so the cache compiles and unit-tests with zero infrastructure
 * via {@link InMemoryVectorIndex}, and a {@code RedisVectorIndex} (RediSearch HNSW) can drop in
 * behind the same interface for multi-instance deployments (Week 2). See
 * {@code docs/semantic-cache.md} §2.
 *
 * <p><strong>Namespace</strong> always encodes the tenant and modality
 * ({@code "{tenantId}:sem:{modality}"}) so isolation (invariant #2) is structural.
 */
public interface VectorIndex {

    /**
     * The FIXED vector width this index can store, or {@code -1} when it accepts any width
     * (the in-memory index compares lengths per query). A fixed-schema backend (RediSearch)
     * declares its width so {@code SemanticCache} can REFUSE a mismatched embedder at boot -
     * failing per-operation instead would be a silently dead semantic tier.
     */
    default int dimension() {
        return -1;
    }


    /**
     * Insert or replace the vector stored under {@code (namespace, id)}.
     *
     * @param ttl entry lifetime; expired entries must never be returned by {@link #query}
     */
    void upsert(String namespace, String id, float[] vector, Map<String, String> metadata, Duration ttl);

    /**
     * K-nearest-neighbour search by cosine similarity, returning only hits at or above
     * {@code threshold}, highest first.
     *
     * @param topK   maximum hits to return
     * @return hits sorted by descending similarity; empty if none qualify
     */
    List<VectorHit> query(String namespace, float[] vector, int topK, double threshold);

    /**
     * Delete every entry whose namespace starts with {@code namespacePrefix}
     * (e.g. {@code "{tenantId}:sem:"} flushes one tenant across all modalities).
     */
    void deleteByPrefix(String namespacePrefix);

    /**
     * Extend the lifetime of an existing {@code (namespace, id)} entry to {@code ttl} from now —
     * the "refresh on hit" / sliding-TTL operation that keeps frequently-served entries warm.
     * No-op if the entry is absent. Default no-op so backends opt in.
     */
    default void refreshTtl(String namespace, String id, Duration ttl) {
        // backends that support TTL refresh override this; others (and test doubles) no-op
    }

    /** A single search hit: the stored id, its cosine similarity to the query, and its metadata. */
    record VectorHit(String id, double similarity, Map<String, String> metadata) { }
}
