package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.core.policy.PolicyKey;
import dev.pointsman.gateway.core.policy.PolicySubject;
import dev.pointsman.gateway.core.policy.PolicyValue;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.PolicyValueSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Arc D step 3: the shadow compares COMPOSED RESULTS and says WHICH level differed. What is
 * pinned, by name:
 *
 * <ul>
 *   <li>M-ALLOW-SHADOW-BOOLEAN: a disagreement carries the LEVEL that differed and both
 *       spellings - a boolean shadow here reports agreement rates that mean nothing.</li>
 *   <li>M-ALLOW-SHADOW-NO-DATA-CONFLATED: a column that is EXPLICIT with NO projected row is
 *       {@code no_data}, never {@code disagree} - absent data must be distinguishable from a
 *       real disagreement, because one is the flip's fallback trigger and the other is
 *       drift.</li>
 *   <li>M-ALLOW-SHADOW-THROWS: the shadow never affects the request - a poisoned snapshot
 *       counts an error and returns.</li>
 * </ul>
 */
class AllowSetShadowTest {

    private final UUID orgId = UUID.randomUUID();
    private final UUID appId = UUID.randomUUID();
    private final UUID keyId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final UUID appScope = Derivation.appScopeId(appId);

    private final PolicyValueSnapshot snapshot = Mockito.mock(PolicyValueSnapshot.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private AllowSetShadow shadow() {
        return new AllowSetShadow(true, snapshot);
    }

    private ScopePath path() {
        return ScopePathShadow.derive(appId, orgId).path();
    }

    private IdentityBundle bundle(AllowPolicy org, AllowPolicy app, AllowPolicy user, AllowPolicy key) {
        return new IdentityBundle(keyId, true, orgId, appId, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                org, app, user, key, null, null, null, null);
    }

    private static PolicyValue scopeRow(UUID scope, String... models) {
        return new PolicyValue(UUID.randomUUID(), scope, PolicySubject.SCOPE, null,
                PolicyKey.ALLOWED_MODELS, Set.of(models));
    }

    private PolicyValue credentialRow(UUID scope, String... models) {
        return new PolicyValue(UUID.randomUUID(), scope, PolicySubject.CREDENTIAL, keyId,
                PolicyKey.ALLOWED_MODELS, Set.of(models));
    }

    private double count(String outcome, String level) {
        var counter = meters.find(AllowSetShadow.COUNTER)
                .tag("outcome", outcome).tag("level", level).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("a projected world agrees - all four contributions covered")
    void agreesWhenProjectionMatches() {
        Mockito.when(snapshot.at(orgScope)).thenReturn(List.of(scopeRow(orgScope, "m-a", "m-b")));
        Mockito.when(snapshot.at(appScope)).thenReturn(List.of(
                scopeRow(appScope, "m-a"), credentialRow(appScope, "m-a")));
        shadow().observe(meters, bundle(
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a", "m-b")),
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a")),
                AllowPolicy.inherit(),
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a"))), path());
        assertThat(count("agree", "none")).isEqualTo(1);
    }

    @Test
    @DisplayName("M-ALLOW-SHADOW-NO-DATA-CONFLATED: explicit column, absent row = no_data, named")
    void projectionGapIsNoDataNotDisagreement() {
        Mockito.when(snapshot.at(Mockito.any())).thenReturn(List.of());
        shadow().observe(meters, bundle(
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a")),
                AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit()), path());
        assertThat(count("no_data", "org")).isEqualTo(1);
        assertThat(meters.find(AllowSetShadow.COUNTER).tag("outcome", "disagree").counters())
                .isEmpty();
    }

    @Test
    @DisplayName("M-ALLOW-SHADOW-BOOLEAN: a drifted row disagrees AND names its level")
    void driftNamesTheLevel() {
        Mockito.when(snapshot.at(orgScope)).thenReturn(List.of(scopeRow(orgScope, "m-a", "m-DRIFTED")));
        Mockito.when(snapshot.at(appScope)).thenReturn(List.of());
        shadow().observe(meters, bundle(
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a", "m-b")),
                AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit()), path());
        assertThat(count("disagree", "org")).isEqualTo(1);
    }

    @Test
    @DisplayName("a phantom row - column INHERIT, row present - is a disagreement, named")
    void phantomRowDisagrees() {
        Mockito.when(snapshot.at(orgScope)).thenReturn(List.of(scopeRow(orgScope, "m-a")));
        Mockito.when(snapshot.at(appScope)).thenReturn(List.of());
        shadow().observe(meters, bundle(
                AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.inherit(), AllowPolicy.inherit()), path());
        assertThat(count("disagree", "org")).isEqualTo(1);
    }

    /**
     * Review finding 8.21. The fold guarded {@code !models.isEmpty()}, so an EXPLICIT column with
     * an empty set contributed NOTHING and the tree composed to unrestricted - the whole catalog -
     * where the column path retains nothing and denies everything. AllowPolicy's own contract:
     * empty is empty, never infinite. Latent (the door refuses such a row, the tree data path is
     * off by default, and the composed-set backstop would report disagree), fixed anyway because the
     * composition logic was wrong, and the V46 CHECK stops a new row reaching it.
     */
    @Test
    @DisplayName("an EXPLICIT column with an empty set composes to EMPTY, never to the whole catalog")
    void anEmptyExplicitColumnIsEmptyNotInfinite() {
        Mockito.when(snapshot.at(Mockito.any())).thenReturn(List.of());
        // The USER level is folded from the column (there is no projected user row by design), so
        // it is where an empty EXPLICIT column reaches the composition; a stored key's level reads
        // its projected credential row instead, and the V46 CHECK keeps that row from being empty.
        IdentityBundle withUser = new IdentityBundle(keyId, true, orgId, appId, UUID.randomUUID(),
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of()), AllowPolicy.inherit(),
                null, null, null, null);
        var composition = shadow().compose(withUser, path());
        assertThat(composition.effective().unrestricted())
                .as("empty is empty: the user level said 'these models' and named none").isFalse();
        assertThat(composition.effective().value()).isEmpty();
    }

    @Test
    @DisplayName("the anonymous key level folds as computed - never a projection gap")
    void anonymousKeyLevelIsComputed() {
        Mockito.when(snapshot.at(Mockito.any())).thenReturn(List.of());
        IdentityBundle anon = new IdentityBundle(null, true, null, null, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.of(AllowPolicyKind.EXPLICIT, List.of("m-a")), null, null, null, null);
        shadow().observe(meters, anon, ScopePathShadow.derive(null, null).path());
        assertThat(count("agree", "none")).isEqualTo(1);
    }

    @Test
    @DisplayName("M-ALLOW-SHADOW-THROWS: a poisoned snapshot counts an error, never escapes")
    void neverAffectsTheRequest() {
        Mockito.when(snapshot.at(Mockito.any())).thenThrow(new IllegalStateException("poisoned"));
        assertThatCode(() -> shadow().observe(meters, bundle(
                AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.inherit(), AllowPolicy.inherit()), path()))
                .doesNotThrowAnyException();
        assertThat(count("error", "none")).isEqualTo(1);
    }

    @Test
    @DisplayName("the flag gates everything - off means zero cost and zero counters")
    void flagOffMeansNothingHappens() {
        AllowSetShadow off = new AllowSetShadow(false, snapshot);
        off.observe(meters, bundle(AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.inherit(), AllowPolicy.inherit()), path());
        assertThat(meters.find(AllowSetShadow.COUNTER).counters()).isEmpty();
        Mockito.verifyNoInteractions(snapshot);
    }
}
