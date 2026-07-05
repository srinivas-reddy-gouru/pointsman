package io.illg.gateway.identity;

import io.illg.gateway.identity.EffectiveAllowSet.Provenance;
import io.illg.gateway.registry.Lifecycle;
import io.illg.gateway.registry.RegistrySnapshot;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-2 unit — the pure A\* computation. REQ-S2-02 (intersection narrows, never widens; INHERIT is
 * the identity; successor expansion AFTER intersection, one hop), REQ-S2-05 (duplicate collapse
 * keeps both provenances) and its REQ-S2-03 core (every A\* member records WHY it is present —
 * Direct vs InheritedFrom, asserted by inheritanceOnCarriesInheritedFromProvenance and
 * duplicateCollapseKeepsBothProvenances), REQ-S2-07 (purity + the algebraic properties, proven by EXHAUSTIVE
 * enumeration over a 4-model domain — jqwik is not on the classpath, verified, and no dependency
 * is added silently), REQ-S2-11 (dangling names inert), REQ-S3-12 (all-INHERIT ≡ standalone key).
 */
class EffectiveAllowSetCalculatorTest {

    private final EffectiveAllowSetCalculator calculator = new EffectiveAllowSetCalculator(true);

    private static final List<String> DOMAIN = List.of("m1", "m2", "m3", "m4");

    /** A snapshot whose catalog is the 4-model domain, all ACTIVE (plus opt-in special rows). */
    private static RegistrySnapshot snapshot(Map<String, RegistrySnapshot.ModelEntry> extra) {
        Map<String, RegistrySnapshot.ModelEntry> models = new HashMap<>();
        for (String id : DOMAIN) {
            models.put(id, entry(id, Lifecycle.ACTIVE, null));
        }
        models.putAll(extra);
        return new RegistrySnapshot(1, models, Map.of(), List.of(), Map.of(), Map.of());
    }

    private static RegistrySnapshot.ModelEntry entry(String id, Lifecycle lifecycle, String successor) {
        return new RegistrySnapshot.ModelEntry("openai", id, null, null, null, null,
                Map.of(), null, null, List.of(), lifecycle, null, successor, null, null);
    }

    private static IdentityBundle bundle(AllowPolicy org, AllowPolicy app, AllowPolicy user,
                                         AllowPolicy key) {
        return new IdentityBundle(null, true, null, null, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, null, org, app, user, key, null, null, null, null);
    }

    private static AllowPolicy explicit(String... models) {
        return new AllowPolicy.Explicit(Set.of(models));
    }

    // ── REQ-S2-02: intersection semantics ─────────────────────────────────────

    @Test
    void keyGrantAbsentFromUsersExplicitSetIsNotInAEff() {
        // The IAM/SCP lesson: the key author cannot grant what the key's owner does not have.
        EffectiveAllowSet aStar = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(),
                        explicit("m1"), explicit("m1", "m2")),
                snapshot(Map.of()), true);
        assertThat(aStar.modelIds()).containsExactly("m1");
        assertThat(aStar.restrictingLevels()).containsExactly("user", "key");
    }

    @Test
    void inheritDropsOutOfTheIntersection() {
        EffectiveAllowSet aStar = calculator.compute(
                bundle(explicit("m1", "m2"), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        AllowPolicy.inherit()),
                snapshot(Map.of()), true);
        assertThat(aStar.modelIds()).containsExactly("m1", "m2");
        assertThat(aStar.restrictingLevels()).containsExactly("org");
    }

    @Test
    void standaloneKeyEqualsAllInheritChain() {
        EffectiveAllowSet standalone = calculator.compute(
                IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE),
                snapshot(Map.of()), true);
        EffectiveAllowSet allInherit = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        AllowPolicy.inherit()),
                snapshot(Map.of()), true);
        assertThat(standalone.modelIds()).isEqualTo(allInherit.modelIds());
        assertThat(standalone.modelIds()).containsExactlyElementsOf(DOMAIN.stream().sorted().toList());
    }

    @Test
    void disjointLevelsYieldEmptyIntersection() {
        EffectiveAllowSet aStar = calculator.compute(
                bundle(explicit("m1"), AllowPolicy.inherit(), AllowPolicy.inherit(), explicit("m2")),
                snapshot(Map.of()), true);
        assertThat(aStar.isEmpty()).isTrue();
        assertThat(aStar.intersectionEmpty()).isTrue();   // flavor (b), REQ-S2-06
    }

    // ── successor expansion + lifecycle (REQ-S2-02 tail, REQ-S2-05) ───────────

    @Test
    void inheritanceOffDropsRetiredEntryWithoutSuccessorSubstitution() {
        RegistrySnapshot snap = snapshot(Map.of("m-old", entry("m-old", Lifecycle.RETIRED, "m1")));
        EffectiveAllowSet aStar = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        explicit("m-old")),
                snap, false);
        assertThat(aStar.isEmpty()).isTrue();
        assertThat(aStar.intersectionEmpty()).isFalse();   // flavor (a): retired, not disjoint
        assertThat(aStar.droppedRetired()).containsEntry("m-old", "m1");
    }

    @Test
    void inheritanceOnCarriesInheritedFromProvenance() {
        RegistrySnapshot snap = snapshot(Map.of("m-old", entry("m-old", Lifecycle.RETIRED, "m1")));
        EffectiveAllowSet aStar = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        explicit("m-old")),
                snap, true);
        assertThat(aStar.modelIds()).containsExactly("m1");
        assertThat(aStar.member("m1").provenances())
                .containsExactly(new Provenance.InheritedFrom("m-old"));
        assertThat(aStar.member("m1").inherited()).isTrue();
    }

    @Test
    void duplicateCollapseKeepsBothProvenances() {
        RegistrySnapshot snap = snapshot(Map.of("m-old", entry("m-old", Lifecycle.RETIRED, "m1")));
        EffectiveAllowSet aStar = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        explicit("m-old", "m1")),
                snap, true);
        assertThat(aStar.size()).isEqualTo(1);            // |A*| < |A| (REQ-S2-05)
        assertThat(aStar.member("m1").provenances()).containsExactlyInAnyOrder(
                Provenance.Direct.INSTANCE, new Provenance.InheritedFrom("m-old"));
    }

    @Test
    void successorEdgeNeverChains() {
        // m-old → m-mid (RETIRED) — the one-hop rule: a retired successor does NOT hop again.
        RegistrySnapshot snap = snapshot(Map.of(
                "m-old", entry("m-old", Lifecycle.RETIRED, "m-mid"),
                "m-mid", entry("m-mid", Lifecycle.RETIRED, "m1")));
        EffectiveAllowSet aStar = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        explicit("m-old")),
                snap, true);
        assertThat(aStar.isEmpty()).isTrue();
        assertThat(aStar.droppedRetired()).containsKey("m-old");
    }

    @Test
    void danglingNamesContributeNothing() {
        EffectiveAllowSet aStar = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        explicit("m1", "not-a-registered-model")),
                snapshot(Map.of()), true);
        assertThat(aStar.modelIds()).containsExactly("m1");   // REQ-S2-11: dangling is inert
    }

    @Test
    void deprecatedStaysInAStarWithItsLifecycleVisible() {
        RegistrySnapshot snap = snapshot(Map.of("m-dep", entry("m-dep", Lifecycle.DEPRECATED, null)));
        EffectiveAllowSet aStar = calculator.compute(
                bundle(AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                        explicit("m-dep")),
                snap, true);
        assertThat(aStar.member("m-dep").lifecycle()).isEqualTo(Lifecycle.DEPRECATED);
    }

    // ── REQ-S2-07: algebraic properties, exhaustively over the 4-model domain ──

    /** Every policy assignment for one level: INHERIT + all 15 non-empty subsets of the domain. */
    private static List<AllowPolicy> allPolicies() {
        List<AllowPolicy> policies = new java.util.ArrayList<>();
        policies.add(AllowPolicy.inherit());
        for (int mask = 1; mask < 16; mask++) {
            Set<String> subset = new HashSet<>();
            for (int bit = 0; bit < 4; bit++) {
                if ((mask & (1 << bit)) != 0) {
                    subset.add(DOMAIN.get(bit));
                }
            }
            policies.add(new AllowPolicy.Explicit(subset));
        }
        return policies;
    }

    @Test
    void inheritIsTheIdentityEverywhere() {
        RegistrySnapshot snap = snapshot(Map.of());
        for (AllowPolicy p : allPolicies()) {
            // Adding INHERIT at any other level never changes A*.
            var base = calculator.compute(bundle(AllowPolicy.inherit(), AllowPolicy.inherit(),
                    AllowPolicy.inherit(), p), snap, true);
            var withInherits = calculator.compute(bundle(AllowPolicy.inherit(), AllowPolicy.inherit(),
                    p, AllowPolicy.inherit()), snap, true);
            assertThat(withInherits.modelIds())
                    .as("INHERIT identity for %s", p)
                    .isEqualTo(base.modelIds());
        }
    }

    @Test
    void intersectionIsCommutativeAcrossLevels() {
        RegistrySnapshot snap = snapshot(Map.of());
        for (AllowPolicy a : allPolicies()) {
            for (AllowPolicy b : allPolicies()) {
                var ab = calculator.compute(bundle(a, AllowPolicy.inherit(), AllowPolicy.inherit(), b),
                        snap, true);
                var ba = calculator.compute(bundle(b, AllowPolicy.inherit(), AllowPolicy.inherit(), a),
                        snap, true);
                assertThat(ab.modelIds()).as("commutativity of %s ∩ %s", a, b)
                        .isEqualTo(ba.modelIds());
            }
        }
    }

    @Test
    void addingARestrictionIsMonotone() {
        RegistrySnapshot snap = snapshot(Map.of());
        for (AllowPolicy a : allPolicies()) {
            var unrestricted = calculator.compute(
                    bundle(a, AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit()),
                    snap, true);
            for (AllowPolicy extra : allPolicies()) {
                var restricted = calculator.compute(
                        bundle(a, AllowPolicy.inherit(), extra, AllowPolicy.inherit()), snap, true);
                assertThat(unrestricted.modelIds())
                        .as("monotonicity: adding %s to %s never enlarges A_eff", extra, a)
                        .containsAll(restricted.modelIds());
            }
        }
    }
}
