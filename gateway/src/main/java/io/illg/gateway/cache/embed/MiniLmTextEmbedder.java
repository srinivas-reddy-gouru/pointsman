package io.illg.gateway.cache.embed;

import io.illg.gateway.cache.Modality;
import io.illg.gateway.cache.content.ContentPart;
import org.springframework.ai.transformers.TransformersEmbeddingModel;

/**
 * Production text embedder: <strong>all-MiniLM-L6-v2</strong> (384-d) run locally via
 * Spring AI's {@link TransformersEmbeddingModel} (ONNX Runtime + DJL tokenizer). Unlike
 * {@link HashingTextEmbedder}, this captures <em>semantic</em> similarity — "What is Java?"
 * and "Tell me about the Java language" land close in vector space — which is what lifts the
 * L2 hit rate toward the Week 2 ≥30% target.
 *
 * <h2>Wiring &amp; cost</h2>
 * <p>Created by {@link io.illg.gateway.cache.CacheBackendConfig} only when
 * {@code illg.cache.embedder=minilm}. The model (~90 MB) is downloaded and initialised once,
 * eagerly, at bean construction. It shares the 384-dim space with the hashing embedder, so the
 * {@link io.illg.gateway.cache.index.VectorIndex} and all namespaces are unchanged — this is a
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
    @Override public String id()         { return "minilm-all-MiniLM-L6-v2"; }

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
