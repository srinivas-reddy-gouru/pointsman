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
        model.afterPropertiesSet();
        embedder = new MiniLmTextEmbedder(model);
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
