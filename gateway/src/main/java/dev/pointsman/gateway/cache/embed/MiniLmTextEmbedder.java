package dev.pointsman.gateway.cache.embed;

import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;
import org.springframework.ai.transformers.TransformersEmbeddingModel;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Production text embedder: <strong>all-MiniLM-L6-v2</strong> (384-d) run locally via
 * Spring AI's {@link TransformersEmbeddingModel} (ONNX Runtime + DJL tokenizer). Unlike
 * {@link HashingTextEmbedder}, this captures <em>semantic</em> similarity — "What is Java?"
 * and "Tell me about the Java language" land close in vector space — which is what lifts the
 * L2 hit rate toward the Week 2 ≥30% target.
 *
 * <h2>Wiring &amp; cost</h2>
 * <p>Created by {@link dev.pointsman.gateway.cache.CacheBackendConfig} when
 * {@code pointsman.cache.embedder=minilm} or by auto-detect (the unset default). The model (~90 MB) is
 * downloaded and initialised once, eagerly, at bean construction, then proven by {@link #warmUp()}
 * before {@link #ready()} flips. It shares the 384-dim space with the hashing embedder, so the
 * {@link dev.pointsman.gateway.cache.index.VectorIndex} and all namespaces are unchanged — this is a
 * pure bean swap behind {@link ContentEmbedder}.
 *
 * <p>MiniLM output is mean-pooled but not guaranteed unit-norm, so we L2-normalise here to honour
 * the {@link ContentEmbedder} contract (dot product == cosine), which also lets a FLAT/HNSW index
 * treat the stored vectors uniformly.
 */
public class MiniLmTextEmbedder implements ContentEmbedder {

    /** all-MiniLM-L6-v2 embedding width. Matches {@link HashingTextEmbedder} so the index is shared. */
    private static final int DIM = 384;

    private final TransformersEmbeddingModel model;

    /** Flipped only by {@link #warmUp()} — loaded is not proven. */
    private final AtomicBoolean ready = new AtomicBoolean(false);

    public MiniLmTextEmbedder(TransformersEmbeddingModel model) {
        this.model = model;
    }

    @Override
    public float[] embed(ContentPart part) {
        if (!(part instanceof ContentPart.TextPart(String text))) {
            throw new IllegalArgumentException("MiniLmTextEmbedder cannot embed " + part.modality());
        }
        float[] v = model.embed(text);
        l2normalise(v);
        return v;
    }

    @Override public int dimension()     { return DIM; }
    @Override public String namespace()  { return "text"; }
    @Override public Modality modality() { return Modality.TEXT; }
    /** The {@code -tok512} suffix is the A-10 drift guard applied to the 128-token artifact fix:
     *  vectors written under the capped artifact are 128-token FRAGMENT vectors, and comparing a
     *  full-window query against them would be the old bug at a new length - the id change
     *  repartitions the L2 scope so they become unreachable and age out by TTL. */
    @Override public String id()         { return "minilm-all-MiniLM-L6-v2-tok512"; }

    /** Ready only after {@link #warmUp()} proves an embed end-to-end — see {@link ContentEmbedder#ready()}. */
    @Override
    public boolean ready() {
        return ready.get();
    }

    /**
     * Readiness probe: runs one real embedding (tokenizer → ONNX session → 384-d vector) and only then
     * flips {@link #ready()}. Called synchronously by {@code CacheBackendConfig.loadMiniLm} at bean
     * construction, so today the embedder is warm before the HTTP port ever binds. If model loading is
     * ever moved off the boot path (async warm-up, lazy init), everything gated on {@code ready()} —
     * L2 lookup/store, the semantic gauge, semantic routing — degrades to MISS/0 instead of blocking
     * requests or serving lexical hits.
     */
    public void warmUp() {
        float[] v = embed(new ContentPart.TextPart("readiness probe: the quick brown fox"));
        boolean degenerate = true;
        for (float x : v) {
            if (x != 0f) {
                degenerate = false;
                break;
            }
        }
        if (v.length != DIM || degenerate) {
            throw new IllegalStateException("MiniLM readiness probe produced a degenerate vector "
                    + "(length " + v.length + ") — refusing to mark the semantic embedder ready");
        }
        ready.set(true);
    }

    private static void l2normalise(float[] v) {
        double sum = 0.0;
        for (float x : v) {
            sum += (double) x * x;
        }
        if (sum == 0.0) {
            return;
        }
        float inv = (float) (1.0 / Math.sqrt(sum));
        for (int i = 0; i < v.length; i++) {
            v[i] *= inv;
        }
    }
}
