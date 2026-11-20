package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.registry.CapabilityVector.Feature;
import dev.pointsman.gateway.registry.CapabilityVector.Modality;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * N-2a — the derivation's semantics matrix, every settled rule pinned in BOTH directions (the
 * warning AND the silence — silence-on-superset is a hard requirement, not an omission). Mutation:
 * invert or drop the subset check in {@link SuccessorNarrowing#derive} → warnings vanish on real
 * narrowing or fire on non-narrowing → red.
 */
class SuccessorNarrowingTest {

    private static CapabilityVector vec(Set<Modality> in, Set<Feature> feats, Integer maxIn, Integer maxOut) {
        return new CapabilityVector(in, Set.of(Modality.TEXT), feats, maxIn, maxOut);
    }

    // ── positive claims ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a lost input modality and a lost feature are each NAMED — actionable, not vague")
    void positiveClaimsNamed() {
        List<String> w = SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT, Modality.IMAGE), Set.of(Feature.TOOLS, Feature.JSON_MODE), null, null),
                vec(Set.of(Modality.TEXT), Set.of(Feature.JSON_MODE), null, null));
        assertThat(w).containsExactly(
                "successor lacks input modality 'image'",
                "successor lacks feature 'tools'");
    }

    @Test
    @DisplayName("silence-on-superset: equal and wider successors produce NO warning")
    void supersetIsSilent() {
        CapabilityVector retired = vec(Set.of(Modality.TEXT, Modality.IMAGE), Set.of(Feature.TOOLS), 100, 50);
        assertThat(SuccessorNarrowing.derive(retired, retired)).as("equal → silent").isEmpty();
        assertThat(SuccessorNarrowing.derive(retired,
                vec(Set.of(Modality.TEXT, Modality.IMAGE, Modality.AUDIO),
                        Set.of(Feature.TOOLS, Feature.REASONING), 200, 99)))
                .as("superset → silent").isEmpty();
    }

    @Test
    @DisplayName("SERVICE_TIERS is a positive claim — losing it warns")
    void serviceTiersLossWarns() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(Feature.SERVICE_TIERS), null, null),
                vec(Set.of(Modality.TEXT), Set.of(), null, null)))
                .containsExactly("successor lacks feature 'service_tiers'");
    }

    @Test
    @DisplayName("TEXT is excluded entirely — implicit, never demanded, never warned")
    void textExcluded() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(), null, null),
                vec(Set.of(), Set.of(), null, null)))
                .isEmpty();
    }

    // ── the streaming claims (the trap a naive ⊇ inverts) ────────────────────────────

    @Test
    @DisplayName("successor ADDS no_streaming → streaming genuinely lost → warn")
    void addedNoStreamingWarns() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(), null, null),
                vec(Set.of(Modality.TEXT), Set.of(Feature.NO_STREAMING), null, null)))
                .containsExactly("streaming lost (successor declares no_streaming)");
    }

    @Test
    @DisplayName("successor DROPS the retired model's no_streaming → widens → silent")
    void droppedNoStreamingIsSilent() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(Feature.NO_STREAMING), null, null),
                vec(Set.of(Modality.TEXT), Set.of(), null, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("a dropped explicit STREAMING declaration is silent — absent = capable (D-REG-3)")
    void droppedStreamingDeclarationIsSilent() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(Feature.STREAMING), null, null),
                vec(Set.of(Modality.TEXT), Set.of(), null, null)))
                .as("the successor still streams — warning here is the cry-wolf failure")
                .isEmpty();
    }

    // ── windows: declared-only comparison, drop ≠ shrink ─────────────────────────────

    @Test
    @DisplayName("both declared, successor lower → warn WITH the values")
    void windowNarrowedWarnsWithValues() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(), 128000, 8192),
                vec(Set.of(Modality.TEXT), Set.of(), 32000, 8192)))
                .containsExactly("max_input narrowed: 128000 → 32000");
    }

    @Test
    @DisplayName("retired declared, successor null → a DROPPED GUARANTEE, distinct wording")
    void windowDroppedGuarantee() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(), 128000, null),
                vec(Set.of(Modality.TEXT), Set.of(), null, null)))
                .containsExactly("max_input guarantee dropped (was 128000)");
    }

    @Test
    @DisplayName("equal-or-higher window → silent; retired-null → silent (no claim to lose)")
    void windowSilenceCases() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(), 100, 50),
                vec(Set.of(Modality.TEXT), Set.of(), 100, 50))).isEmpty();
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(), null, null),
                vec(Set.of(Modality.TEXT), Set.of(), 8, 8))).isEmpty();
    }

    @Test
    @DisplayName("max_output narrows independently of max_input")
    void maxOutputIndependent() {
        assertThat(SuccessorNarrowing.derive(
                vec(Set.of(Modality.TEXT), Set.of(), 100, 8192),
                vec(Set.of(Modality.TEXT), Set.of(), 100, 4096)))
                .containsExactly("max_output narrowed: 8192 → 4096");
    }
}
