package dev.pointsman.gateway.cache.verify;

import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.index.VectorIndex;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LexicalOverlapHitVerifierTest {

    private final LexicalOverlapHitVerifier verifier = new LexicalOverlapHitVerifier(0.5);

    private static VectorIndex.VectorHit hit(String storedQuery) {
        Map<String, String> meta = storedQuery == null ? Map.of() : Map.of("q", storedQuery);
        return new VectorIndex.VectorHit("id1", 0.99, meta);
    }

    private static ContentPart query(String text) {
        return new ContentPart.TextPart(text);
    }

    @Test
    void requiresQueryText() {
        assertThat(verifier.requiresQueryText()).isTrue();
    }

    @Test
    void acceptsIdenticalText() {
        assertThat(verifier.accept(query("What is the capital of France"),
                hit("What is the capital of France"))).isTrue();
    }

    @Test
    void acceptsHighOverlapAboveFloor() {
        // {what,is,java} vs {what,is,the,java,language}: ∩=3, ∪=5 → 0.6 ≥ 0.5
        assertThat(verifier.accept(query("what is java"), hit("what is the java language"))).isTrue();
    }

    @Test
    void rejectsDisjointVocabularyEvenAtHighSimilarity() {
        // The embedder said 0.99 similar, but no shared words → reject (the false-positive guard).
        assertThat(verifier.accept(query("how to reset my password"),
                hit("how to change my username"))).isFalse();
    }

    @Test
    void acceptsWhenCandidateHasNoStoredText() {
        // Entry written before verification was enabled → don't strand it.
        assertThat(verifier.accept(query("anything at all here"), hit(null))).isTrue();
    }
}
