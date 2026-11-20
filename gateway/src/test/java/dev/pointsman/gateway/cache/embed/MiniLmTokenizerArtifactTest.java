package dev.pointsman.gateway.cache.embed;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The tokenizer-artifact pins behind the 128-token wrong-answer bug (M-PREFIX-NOT-WHOLE's
 * estate-runnable half). The live failure: two 30k-token documents sharing only their opening
 * embedded to cosine 1.0000 and the second was served the first's answer - because the tokenizer
 * artifact Spring AI downloads by default carries {@code truncation.max_length: 128}, so
 * everything past ~128 tokens was invisible to the match. The embedding is a deterministic
 * function of the token ids, so identical ids GUARANTEE the cosine-1.0000 collision; these pins
 * assert at the id level against the BAKED artifact, through the exact DJL entry point Spring AI
 * uses ({@code HuggingFaceTokenizer.newInstance(InputStream, Map)} with no options), and run in
 * the estate with no model download. The cosine-level twin lives in
 * {@link MiniLmTextEmbedderTest} behind {@code -Dpointsman.test.minilm=true}.
 */
class MiniLmTokenizerArtifactTest {

    private static HuggingFaceTokenizer tokenizer;

    @BeforeAll
    static void load() throws Exception {
        // EXACTLY the production construction: the baked artifact, stream + empty options.
        try (var in = MiniLmTokenizerArtifactTest.class
                .getResourceAsStream("/onnx/all-MiniLM-L6-v2/tokenizer.json")) {
            assertThat(in).as("the baked tokenizer artifact is on the classpath").isNotNull();
            tokenizer = HuggingFaceTokenizer.newInstance(in, Map.of());
        }
    }

    @AfterAll
    static void close() {
        if (tokenizer != null) {
            tokenizer.close();
        }
    }

    @Test
    void actualEmbedderHonorsConfiguredCharacterBoundWithoutChangingItsTokenWindow() {
        var artifact = new org.springframework.core.io.ClassPathResource("onnx/all-MiniLM-L6-v2/tokenizer.json");
        var limited = new MiniLmTextEmbedder(null, artifact, 32, 1);
        var defaults = new MiniLmTextEmbedder(null, artifact);
        var whitespaceRich = new dev.pointsman.gateway.cache.content.ContentPart.TextPart("hello" + " ".repeat(40));
        assertThat(limited.fits(whitespaceRich)).isFalse();
        assertThat(defaults.fits(whitespaceRich)).isTrue();
        assertThat(defaults.fits(new dev.pointsman.gateway.cache.content.ContentPart.TextPart(" ".repeat(16_385)))).isFalse();
        assertThat(defaults.fits(new dev.pointsman.gateway.cache.content.ContentPart.TextPart("word ".repeat(600)))).isFalse();
        assertThat(limited.maxInputTokens()).isEqualTo(defaults.maxInputTokens());
        assertThat(limited.id()).isEqualTo(defaults.id());
    }

    private static String words(String seed, int count) {
        String[] w = seed.split(" ");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(w[i % w.length]).append(' ');
        }
        return sb.toString().trim();
    }

    @Test
    @DisplayName("M-PREFIX-NOT-WHOLE: texts sharing a 200-token prefix must not tokenize identically")
    void aSharedPrefixIsNotTheWholeIdentity() {
        // 200 one-token words of shared prefix, then total divergence. Under the 128-capped
        // artifact both encode to the SAME 128 ids -> same vector -> cosine 1.0000 -> the wrong
        // answer served on live traffic. The window must reach past the shared prefix.
        String common = words("the quarterly report covers revenue growth across all regions with detail", 200);
        String a = common + " " + words("population density in european capitals varies with urban concentration", 250);
        String b = common + " " + words("machine learning pipelines require feature engineering with gradient boosting", 250);
        assertThat(tokenizer.encode(a).getIds())
                .as("divergence after a 200-token shared prefix must be visible to the embedding")
                .isNotEqualTo(tokenizer.encode(b).getIds());
    }

    @Test
    @DisplayName("the window is the model's real 512, not the artifact's 128")
    void theWindowIsTheModelsReal512() {
        // A 300-word text must survive past 128 ids...
        long ids300 = tokenizer.encode(words("gateway routing budget quality latency cost", 300)).getIds().length;
        assertThat(ids300).as("a 300-token text is not cut at 128").isGreaterThan(290L);
        // ...and an over-long text still truncates AT the model's absolute position limit:
        // all-MiniLM-L6-v2 has 512 learned positions, so an uncapped artifact would crash the
        // ONNX session on long input. Truncation stays; only its number was wrong.
        long idsLong = tokenizer.encode(words("gateway routing budget quality latency cost", 2000)).getIds().length;
        assertThat(idsLong).as("truncation survives at the model's real window").isEqualTo(512L);
    }

    @Test
    @DisplayName("short inputs are not padded to a fixed length")
    void shortInputsAreNotPadded() {
        // The as-downloaded artifact also PADDED every input to a fixed 128, so a 10-token
        // prompt paid 128-token inference. Single-sequence embedding needs no padding at all.
        long ids = tokenizer.encode(words("what is a virtual thread", 10)).getIds().length;
        assertThat(ids).as("a 10-word prompt encodes to ~12 ids, not a padded block")
                .isLessThan(20L);
    }
}
