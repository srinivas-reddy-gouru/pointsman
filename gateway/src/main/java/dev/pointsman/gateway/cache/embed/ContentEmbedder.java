package dev.pointsman.gateway.cache.embed;

import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;

/**
 * L2 driver: maps a {@link ContentPart} to a vector in a modality-specific space, plus the
 * metadata needed to index and query it (dimension, namespace token, modality).
 *
 * <p>Embedding spaces don't mix, so each modality has its own embedder, dimension, and Redis
 * namespace ({@code docs/semantic-cache.md} §6). v0.1 ships {@link HashingTextEmbedder}
 * (dependency-free, deterministic); the production-quality swap-in is a MiniLM-L6-v2 ONNX
 * embedder behind this same interface (Week 2 / v0.2), and CLIP for images (v0.2).
 */
public interface ContentEmbedder {

    /**
     * @param part a part whose {@link ContentPart#modality()} equals {@link #modality()}
     * @return a vector of length {@link #dimension()}, L2-normalised so dot product == cosine
     */
    float[] embed(ContentPart part);

    /** Vector length, e.g. 384 (MiniLM/this hashing embedder) or 512 (CLIP). */
    int dimension();

    /** Lower-case namespace token, e.g. {@code "text"} — used in the L2 key namespace. */
    String namespace();

    /** The modality this embedder handles. */
    Modality modality();

    /**
     * Stable identity of this embedder — model + version, e.g. {@code "hashing-text-v1"} or
     * {@code "minilm-all-MiniLM-L6-v2"}. Folded into the L2 cache scope so swapping or upgrading the
     * embedder starts a <em>fresh partition</em> instead of comparing new query vectors against old,
     * incompatible ones (embedding-model drift — the #1 semantic-cache pitfall; see audit A-10).
     */
    String id();

    /**
     * Whether this embedder is warmed and safe to serve: its model is loaded <em>and</em> has produced
     * one successful embedding. Everything embed-driven gates on this — a not-ready embedder means the
     * L2 semantic cache MISSES (never a lexical-fallback hit, never a block, never a wait) and the
     * {@code gateway.cache.embedder.semantic} gauge reads 0, so neither the cache nor the gauge can
     * claim semantic matching before it actually works. Embedders with nothing to load (hashing) are
     * born ready via this default.
     */
    default boolean ready() {
        return true;
    }
}
