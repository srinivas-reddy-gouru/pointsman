package dev.pointsman.gateway.cache.index;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link VectorIndex}: a per-namespace map of vectors with brute-force cosine KNN and
 * lazy TTL expiry. Thread-safe via {@link ConcurrentHashMap}.
 *
 * <h2>Scope</h2>
 * <p>Correct and fast enough for a single gateway instance and for tests (no Redis, no Docker).
 * It is the default L2 backend for v0.1. A {@code RedisVectorIndex} (RediSearch HNSW, shared
 * across instances) replaces it behind the {@link VectorIndex} seam in Week 2 — no caller change.
 *
 * <p>Brute force is O(n) per query; fine while a tenant's hot set is small. The vector store is
 * not a system of record — entries are TTL'd and a cold start simply re-misses, so unbounded
 * growth is bounded by TTL plus eviction (deferred to the Redis backend).
 *
 * <p>Instantiated as the default {@link VectorIndex} bean by
 * {@link dev.pointsman.gateway.cache.CacheBackendConfig} when {@code pointsman.cache.vector-backend}
 * is {@code memory} (or unset). Set it to {@code redis} to switch to {@link RedisVectorIndex}.
 */
public class InMemoryVectorIndex implements VectorIndex {

    /** namespace → (id → entry). */
    private final Map<String, Map<String, Entry>> store = new ConcurrentHashMap<>();

    @Override
    public void upsert(String namespace, String id, float[] vector,
                       Map<String, String> metadata, Duration ttl) {
        long expiresAt = System.currentTimeMillis() + ttl.toMillis();
        store.computeIfAbsent(namespace, k -> new ConcurrentHashMap<>())
             .put(id, new Entry(vector, Map.copyOf(metadata), expiresAt));
    }

    @Override
    public List<VectorHit> query(String namespace, float[] vector, int topK, double threshold) {
        Map<String, Entry> bucket = store.get(namespace);
        if (bucket == null || bucket.isEmpty()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        List<VectorHit> hits = new ArrayList<>();

        for (var e : bucket.entrySet()) {
            Entry entry = e.getValue();
            if (entry.expiresAt <= now) {
                bucket.remove(e.getKey(), entry); // lazy expiry
                continue;
            }
            double sim = cosine(vector, entry.vector);
            if (sim >= threshold) {
                hits.add(new VectorHit(e.getKey(), sim, entry.metadata));
            }
        }
        hits.sort(Comparator.comparingDouble(VectorHit::similarity).reversed());
        return hits.size() > topK ? hits.subList(0, topK) : hits;
    }

    @Override
    public void deleteByPrefix(String namespacePrefix) {
        store.keySet().removeIf(ns -> ns.startsWith(namespacePrefix));
    }

    @Override
    public void refreshTtl(String namespace, String id, Duration ttl) {
        Map<String, Entry> bucket = store.get(namespace);
        if (bucket == null) {
            return;
        }
        long expiresAt = System.currentTimeMillis() + ttl.toMillis();
        bucket.computeIfPresent(id, (k, e) -> new Entry(e.vector, e.metadata, expiresAt));
    }

    // ── internals ───────────────────────────────────────────────────────────────

    /**
     * Cosine similarity. Vectors from {@code ContentEmbedder} are L2-normalised, so this is
     * effectively a dot product; we still divide by the norms to stay correct for any embedder.
     */
    static double cosine(float[] a, float[] b) {
        if (a.length != b.length) {
            return -1.0; // incomparable dimensions never match
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na  += (double) a[i] * a[i];
            nb  += (double) b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0.0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private record Entry(float[] vector, Map<String, String> metadata, long expiresAt) { }
}
