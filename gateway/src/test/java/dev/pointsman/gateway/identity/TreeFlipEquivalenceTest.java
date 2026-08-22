package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.core.policy.PolicyKey;
import dev.pointsman.gateway.core.policy.PolicySubject;
import dev.pointsman.gateway.core.policy.PolicyValue;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.PolicyValueSnapshot;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc D step 4: THE FLIP'S LAW. The design's claim, pinned: the tree-side composition
 * "produces the same answer for every configuration that exists today, because the same four
 * contributions are present". So for a fully projected world, compose -> computeFromRaw must
 * equal compute() - members, provenance and droppedRetired alike, because computeFromRaw IS
 * compute's post-processing (one successor expansion, one lifecycle filter, whichever side
 * composed). And the new capability is named: a policy authored ONLY through the tree door
 * tightens the tree answer - the thing the flip makes live.
 */
class TreeFlipEquivalenceTest {

    private final UUID orgId = UUID.randomUUID();
    private final UUID appId = UUID.randomUUID();
    private final UUID keyId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final UUID appScope = Derivation.appScopeId(appId);

    private final PolicyValueSnapshot rows = Mockito.mock(PolicyValueSnapshot.class);
    private final AllowSetShadow shadow = new AllowSetShadow(true, rows);
    private final EffectiveAllowSetCalculator calculator = new EffectiveAllowSetCalculator(true);

    private static RegistrySnapshot snapshot() {
        Map<String, RegistrySnapshot.ModelEntry> models = new HashMap<>();
        models.put("m-a", entry("m-a", Lifecycle.ACTIVE, null));
        models.put("m-b", entry("m-b", Lifecycle.ACTIVE, null));
        models.put("m-old", entry("m-old", Lifecycle.RETIRED, "m-a"));
        return new RegistrySnapshot(1, models, Map.of(), List.of(), Map.of(), Map.of());
    }

    private static RegistrySnapshot.ModelEntry entry(String id, Lifecycle lifecycle, String successor) {
        return new RegistrySnapshot.ModelEntry("openai", id, null, null, null, null,
                Map.of(), null, null, List.of(), lifecycle, null, successor, null, null);
    }

    private IdentityBundle bundle(AllowPolicy org, AllowPolicy app, AllowPolicy key) {
        return new IdentityBundle(keyId, true, orgId, appId, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                org, app, AllowPolicy.inherit(), key, null, null, null, null);
    }

    private ScopePath path() {
        return ScopePathShadow.derive(appId, orgId).path();
    }

    private EffectiveAllowSet treeAnswer(IdentityBundle bundle, RegistrySnapshot snapshot) {
        var effective = shadow.compose(bundle, path()).effective();
        return calculator.computeFromRaw(
                effective.unrestricted() ? null : effective.value(),
                effective.unrestricted() ? Set.of() : Set.of("tree"),
                snapshot, true);
    }

    @Test
    @DisplayName("a projected world: the tree's answer EQUALS the calculator's, post-processing included")
    void projectedWorldAnswersAgree() {
        // org allows a grandfathered retired name + a live one; app narrows; key narrows again.
        // The retired name's successor stand-in must survive BOTH routes identically.
        Mockito.when(rows.at(orgScope)).thenReturn(List.of(
                new PolicyValue(UUID.randomUUID(), orgScope, PolicySubject.SCOPE, null,
                        PolicyKey.ALLOWED_MODELS, Set.of("m-a", "m-b", "m-old"))));
        Mockito.when(rows.at(appScope)).thenReturn(List.of(
                new PolicyValue(UUID.randomUUID(), appScope, PolicySubject.SCOPE, null,
                        PolicyKey.ALLOWED_MODELS, Set.of("m-a", "m-old")),
                new PolicyValue(UUID.randomUUID(), appScope, PolicySubject.CREDENTIAL, keyId,
                        PolicyKey.ALLOWED_MODELS, Set.of("m-a", "m-old"))));
        IdentityBundle bundle = bundle(
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a", "m-b", "m-old")),
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a", "m-old")),
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a", "m-old")));
        RegistrySnapshot snap = snapshot();

        EffectiveAllowSet old = calculator.compute(bundle, snap);
        EffectiveAllowSet tree = treeAnswer(bundle, snap);

        assertThat(tree.members().keySet()).isEqualTo(old.members().keySet());
        assertThat(tree.droppedRetired()).isEqualTo(old.droppedRetired());
        // the stand-in provenance survives the tree route too
        assertThat(tree.members().get("m-a").inherited())
                .isEqualTo(old.members().get("m-a").inherited());
    }

    @Test
    @DisplayName("an all-INHERIT world: both routes answer the full catalog")
    void unrestrictedWorldsAgree() {
        Mockito.when(rows.at(Mockito.any())).thenReturn(List.of());
        IdentityBundle bundle = bundle(AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.inherit());
        RegistrySnapshot snap = snapshot();
        assertThat(treeAnswer(bundle, snap).members().keySet())
                .isEqualTo(calculator.compute(bundle, snap).members().keySet());
    }

    @Test
    @DisplayName("the new capability, named: a tree-door-only policy tightens the tree answer")
    void treeDoorOnlyPolicyTightens() {
        // A policy authored through the SCOPE door at the org's projected scope, with NO
        // column twin: the columns say unrestricted, the tree says m-a only. This is what
        // the flip makes live - and while the flag is off, exactly what the shadow reports
        // as a phantom-row disagreement rather than silently serving.
        Mockito.when(rows.at(orgScope)).thenReturn(List.of(
                new PolicyValue(UUID.randomUUID(), orgScope, PolicySubject.SCOPE, null,
                        PolicyKey.ALLOWED_MODELS, Set.of("m-a"))));
        Mockito.when(rows.at(appScope)).thenReturn(List.of());
        IdentityBundle bundle = bundle(AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.inherit());
        RegistrySnapshot snap = snapshot();

        assertThat(calculator.compute(bundle, snap).members().keySet())
                .as("the columns know nothing of the tree policy")
                .containsExactlyInAnyOrder("m-a", "m-b");
        assertThat(treeAnswer(bundle, snap).members().keySet())
                .as("the tree door's policy decides once the flag is on")
                .containsExactly("m-a");
    }
}
