package dev.pointsman.gateway.cache.embed;

import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class HashingTextEmbedderTest {

    private final HashingTextEmbedder embedder = new HashingTextEmbedder();

    private float[] embed(String text) {
        return embedder.embed(new ContentPart.TextPart(text));
    }

    /** Local cosine — keeps this test independent of the index package. */
    private static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na  += (double) a[i] * a[i];
            nb  += (double) b[i] * b[i];
        }
        return (na == 0 || nb == 0) ? 0.0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    @Test
    void reportsTextSeam() {
        assertThat(embedder.dimension()).isEqualTo(384);
        assertThat(embedder.namespace()).isEqualTo("text");
        assertThat(embedder.modality()).isEqualTo(Modality.TEXT);
    }

    @Test
    void vectorIsL2Normalised() {
        float[] v = embed("the quick brown fox jumps over the lazy dog");
        double norm = 0;
        for (float x : v) {
            norm += (double) x * x;
        }
        assertThat(Math.sqrt(norm)).isCloseTo(1.0, within(1e-4));
    }

    @Test
    void identicalTextIsCosineOne() {
        assertThat(cosine(embed("What is the capital of France"),
                          embed("What is the capital of France")))
                .isCloseTo(1.0, within(1e-6));
    }

    @Test
    void caseAndPunctuationDoNotChangeTokens() {
        // The embedder lower-cases and tokenises on alphanumerics, so these are identical.
        assertThat(cosine(embed("What is the capital of France?"),
                          embed("what is the capital of france")))
                .isCloseTo(1.0, within(1e-6));
    }

    @Test
    void unrelatedTextHasLowSimilarity() {
        assertThat(cosine(embed("What is the capital of France"),
                          embed("Explain the offside rule in football")))
                .isLessThan(0.5);
    }

    @Test
    void emptyTextYieldsZeroVector() {
        for (float x : embed("")) {
            assertThat(x).isZero();
        }
    }
}
