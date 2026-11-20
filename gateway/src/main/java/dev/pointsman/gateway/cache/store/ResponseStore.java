package dev.pointsman.gateway.cache.store;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;

import java.time.Duration;
import java.util.Optional;

/**
 * Stores the cached response <em>body</em> keyed by the L2 {@code responseId}, separate from the
 * {@link dev.pointsman.gateway.cache.index.VectorIndex} (which holds only the vectors that map a query to
 * that id).
 *
 * <h2>Why this is its own seam</h2>
 * <p>The body store <strong>must share the same locality as the vector index</strong>. With the
 * Redis vector backend the vectors are shared across gateway instances, so a query on instance B
 * can match a vector that instance A wrote — but it can only return an answer if the body is also
 * reachable from B. A per-process body cache silently degrades every cross-instance hit into a miss
 * (the vector is found, the body is {@code null}). Pairing this seam with {@code VectorIndex} under
 * the same {@code pointsman.cache.vector-backend} switch keeps the two consistent:
 * {@code memory → Caffeine}, {@code redis → Redis}.
 *
 * <p>Implementations fail open: a read miss (or any internal error) is reported as
 * {@link Optional#empty()}, never an exception that could break a request.
 */
public interface ResponseStore {

    /** Store {@code response} under {@code id} with the given lifetime (must match the vector TTL). */
    void put(String id, ChatCompletionResponse response, Duration ttl);

    /** @return the stored response, or {@link Optional#empty()} if absent/expired. */
    Optional<ChatCompletionResponse> get(String id);

    /**
     * Extend the lifetime of an existing entry to {@code ttl} from now (refresh on hit / sliding
     * TTL). No-op if absent. Default no-op so backends opt in; must stay paired with the vector's
     * {@link dev.pointsman.gateway.cache.index.VectorIndex#refreshTtl} so body and vector age together.
     */
    default void refreshTtl(String id, Duration ttl) {
        // backends that support TTL refresh override this
    }

    /** Remove every stored response (used by the cache invalidation API). Default no-op. */
    default void clear() {
        // real backends override this
    }
}
