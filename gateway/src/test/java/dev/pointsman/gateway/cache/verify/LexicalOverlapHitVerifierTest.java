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
    void rejectsWhenCandidateHasNoStoredText() {
        // Verification cannot attest an entry without its source text; recompute it.
        assertThat(verifier.accept(query("anything at all here"), hit(null))).isFalse();
    }

    @Test
    void rejectsChangedAmountDespiteNearIdenticalWording() {
        assertThat(verifier.accept(query("Calculate the invoice total for 100 widgets at 20 dollars each"),
                hit("Calculate the invoice total for 1000 widgets at 20 dollars each"))).isFalse();
    }

    @Test
    void rejectsChangedIdentifierDespiteHighOverlap() {
        assertThat(verifier.accept(query("Please summarize the status of order AB123 for this customer"),
                hit("Please summarize the status of order AB124 for this customer"))).isFalse();
    }

    @Test
    void rejectsChangedSignsAndRatios() {
        assertThat(verifier.accept(query("Explain the result for a balance of -100 in this account"),
                hit("Explain the result for a balance of 100 in this account"))).isFalse();
        assertThat(verifier.accept(query("Explain the probability ratio 1/2 for this experiment"),
                hit("Explain the probability ratio 2/1 for this experiment"))).isFalse();
    }

    @Test
    void preservesNumericOrderAndMultiplicity() {
        assertThat(verifier.accept(query("Compute the result of 10 minus 20 for this report"),
                hit("Compute the result of 20 minus 10 for this report"))).isFalse();
        assertThat(verifier.accept(query("Compute the result of adding 10 and 10 for this report"),
                hit("Compute the result of adding 10 for this report"))).isFalse();
    }

    @Test
    void acceptsParaphraseWithIdenticalNumericTokens() {
        assertThat(verifier.accept(query("Please show the status of order AB123 today"),
                hit("Show the status of order AB123 today please"))).isTrue();
    }

    @Test
    void rejectsDifferentNonLatinTextInsteadOfComparingTwoEmptySets() {
        assertThat(verifier.accept(query("東京の天気"), hit("大阪の天気"))).isFalse();
        assertThat(verifier.accept(query("東京の天気"), hit("東京の天気"))).isTrue();
    }

    @Test
    void preservesUnicodeNumbers() {
        assertThat(verifier.accept(query("Please calculate the total for ١٠ items in the order"),
                hit("Please calculate the total for ٢٠ items in the order"))).isFalse();
    }

    @Test
    void rejectsTheObservedHashCollisionDespiteCosineOne() {
        var collision = new LexicalOverlapHitVerifier(0.4);
        assertThat(collision.accept(query("ingress unique 18d7190fbc9d6910/11819: 452551086"),
                hit("ingress unique 18d7190fbc9d6910/10889: 994316344"))).isFalse();
    }

    @Test
    void emptyLexicalEvidenceIsNotAgreement() {
        assertThat(verifier.accept(query("☀️☀️☀️"), hit("🌧️🌧️🌧️"))).isFalse();
        assertThat(verifier.accept(query("☀️☀️☀️"), hit("☀️☀️☀️"))).isTrue();
    }

}
