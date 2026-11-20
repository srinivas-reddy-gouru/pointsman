package dev.pointsman.gateway.cache.embed;

import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Dependency-free, deterministic text embedder using the <em>hashing trick</em>
 * (feature hashing) over word unigrams and bigrams into a fixed 384-dim space.
 *
 * <h2>Why this exists (and its limits)</h2>
 * <p>It needs no model download, no native runtime, and no network — so the L2 path
 * compiles, boots, and is unit-testable on any JVM with zero infrastructure. Cosine
 * similarity here reflects <strong>lexical</strong> overlap: it reliably catches
 * punctuation/whitespace/casing variants and light reorderings, but it does NOT capture
 * deep paraphrase semantics (e.g. "What is Java?" vs "Tell me about the Java language").
 *
 * <p>The production-quality semantic embedder is <strong>all-MiniLM-L6-v2</strong> (384-d,
 * ONNX via {@code spring-ai-transformers}) — a drop-in replacement behind {@link ContentEmbedder}
 * with no change to {@code SemanticCache}. Keeping the dimension at 384 means swapping the bean
 * doesn't touch any index wiring. See {@code docs/semantic-cache.md} §5.
 *
 * <p>Instantiated as the text {@link ContentEmbedder} bean by
 * {@link dev.pointsman.gateway.cache.CacheBackendConfig} when {@code pointsman.cache.embedder} is
 * {@code hashing}. When the property is unset the default is {@code auto}: MiniLM is loaded and
 * this embedder is only the loud fallback if that load fails. Set {@code minilm} to require
 * {@link MiniLmTextEmbedder} outright.
 */
public class HashingTextEmbedder implements ContentEmbedder {

    private static final int DIM = 384;
    private static final Pattern TOKEN = Pattern.compile("[\\p{Alnum}]+");

    @Override
    public float[] embed(ContentPart part) {
        if (!(part instanceof ContentPart.TextPart(String text))) {
            throw new IllegalArgumentException("HashingTextEmbedder cannot embed " + part.modality());
        }
        float[] v = new float[DIM];
        String[] tokens = tokenise(text);

        for (int i = 0; i < tokens.length; i++) {
            addFeature(v, tokens[i]);                              // unigram
            if (i + 1 < tokens.length) {
                addFeature(v, tokens[i] + " " + tokens[i + 1]);   // bigram (light word-order signal)
            }
        }
        l2normalise(v);
        return v;
    }

    @Override public int dimension()    { return DIM; }
    @Override public String namespace() { return "text"; }
    @Override public Modality modality(){ return Modality.TEXT; }
    @Override public String id()        { return "hashing-text-v1"; }

    // ── internals ───────────────────────────────────────────────────────────────

    private static String[] tokenise(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        var m = TOKEN.matcher(lower);
        var out = new java.util.ArrayList<String>();
        while (m.find()) {
            out.add(m.group());
        }
        return out.toArray(new String[0]);
    }

    /** Hash a feature to a bucket with a signed weight (the signed-hashing trick reduces collisions). */
    private static void addFeature(float[] v, String feature) {
        int h = fnv1a(feature);
        int bucket = Math.floorMod(h, DIM);
        float sign = ((h >>> 31) & 1) == 0 ? 1f : -1f;
        v[bucket] += sign;
    }

    /** 32-bit FNV-1a — stable across JVMs (unlike {@link String#hashCode()} guarantees in spirit). */
    private static int fnv1a(String s) {
        int hash = 0x811c9dc5;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            hash ^= (b & 0xff);
            hash *= 0x01000193;
        }
        return hash;
    }

    private static void l2normalise(float[] v) {
        double sum = 0.0;
        for (float x : v) {
            sum += (double) x * x;
        }
        if (sum == 0.0) {
            return; // all-zero (empty text) — leave as zero vector; SemanticCache guards min-length
        }
        float inv = (float) (1.0 / Math.sqrt(sum));
        for (int i = 0; i < v.length; i++) {
            v[i] *= inv;
        }
    }
}
