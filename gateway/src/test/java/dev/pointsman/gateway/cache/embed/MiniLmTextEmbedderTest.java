package dev.pointsman.gateway.cache.embed;

import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.transformers.TransformersEmbeddingModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-model test for {@link MiniLmTextEmbedder}. Gated behind {@code -Dpointsman.test.minilm=true}
 * because it downloads ~90 MB (all-MiniLM-L6-v2 ONNX + tokenizer) on first run and loads the ONNX
 * runtime — too heavy for the default CI suite. Run on demand:
 * <pre>./mvnw -Dpointsman.test.minilm=true -Dtest=MiniLmTextEmbedderTest test</pre>
 *
 * <p>Asserts the {@link ContentEmbedder} contract that the cache relies on: fixed 384-d output,
 * unit norm (so dot product == cosine), and that semantic paraphrases land far closer than
 * unrelated text — the whole reason for swapping off the lexical hashing embedder.
 */
@EnabledIfSystemProperty(named = "pointsman.test.minilm", matches = "true")
class MiniLmTextEmbedderTest {

    private static MiniLmTextEmbedder embedder;

    @BeforeAll
    static void loadModel() throws Exception {
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        // The BAKED tokenizer, exactly as CacheBackendConfig.loadMiniLm wires it - the remote
        // default artifact is 128-capped (the wrong-answer bug this class now pins against).
        model.setTokenizerResource(
                dev.pointsman.gateway.cache.CacheBackendConfig.BAKED_MINILM_TOKENIZER);
        model.afterPropertiesSet();
        embedder = new MiniLmTextEmbedder(model);
    }

    private static String words(String seed, int count) {
        String[] w = seed.split(" ");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(w[i % w.length]).append(' ');
        }
        return sb.toString().trim();
    }

    /**
     * M-PREFIX-NOT-WHOLE, the cosine half (the id-level half runs in the estate via
     * {@link MiniLmTokenizerArtifactTest}): two texts sharing a 200-token prefix and diverging
     * completely after it must NOT embed identically. This is the assertion that would have
     * caught the live wrong-answer (two 30k documents, shared opening, cosine 1.0000, second
     * served the first's answer) and did not exist. RED against the remote default artifact
     * (truncation.max_length 128); green with the baked 512 artifact.
     */
    @Test
    void sharedPrefixMustNotEmbedIdentically() {
        String common = words("the quarterly report covers revenue growth across all regions with detail", 200);
        float[] a = embed(common + " " + words("population density in european capitals varies widely", 250));
        float[] b = embed(common + " " + words("machine learning pipelines require gradient boosting models", 250));
        assertThat(cosine(a, b))
                .as("divergence after a shared 200-token prefix must move the vector")
                .isLessThan(0.9999);
    }

    private static float[] embed(String text) {
        return embedder.embed(new ContentPart.TextPart(text));
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
        }
        return dot; // both are unit-normalised → dot product is cosine
    }

    @Test
    void producesUnitNorm384dVectors() {
        float[] v = embed("What is the capital of France?");
        assertThat(v).hasSize(384);
        assertThat(embedder.dimension()).isEqualTo(384);
        assertThat(embedder.modality()).isEqualTo(Modality.TEXT);

        double norm = Math.sqrt(cosine(v, v));
        assertThat(norm).isCloseTo(1.0, org.assertj.core.api.Assertions.within(1e-4));
    }

    @Test
    void identicalTextIsCosineOne() {
        float[] a = embed("Explain how virtual threads work in Java 21.");
        float[] b = embed("Explain how virtual threads work in Java 21.");
        assertThat(cosine(a, b)).isCloseTo(1.0, org.assertj.core.api.Assertions.within(1e-5));
    }

    @Test
    void paraphraseIsCloserThanUnrelatedText() {
        float[] q = embed("What is Java?");
        float[] paraphrase = embed("Tell me about the Java programming language.");
        float[] unrelated = embed("How do I bake sourdough bread?");

        double simParaphrase = cosine(q, paraphrase);
        double simUnrelated = cosine(q, unrelated);

        // The whole point of MiniLM over the hashing embedder: capture meaning, not just lexical overlap.
        assertThat(simParaphrase).isGreaterThan(simUnrelated);
        assertThat(simParaphrase).isGreaterThan(0.5);
    }
}
