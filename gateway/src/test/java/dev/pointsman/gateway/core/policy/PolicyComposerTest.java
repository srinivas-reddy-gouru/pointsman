package dev.pointsman.gateway.core.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc B: the INTERSECT composition, pure. The law is EffectiveAllowSetCalculator's restated
 * over the tree: silence contributes nothing, speech can only narrow, all-silent composes to
 * "unrestricted" as an ABSENT value (never a materialized catalog - the composer does not know
 * the registry), and a conflict that empties the set is flagged as such, distinct from both.
 *
 * <p>Provenance is per entry: a level is BINDING when it removed something from the running
 * set. Under INTERSECT there is no single winner to name, and pretending there is one would
 * be the lie the preview exists to avoid.
 */
class PolicyComposerTest {

    private static final UUID ROOT = UUID.randomUUID();
    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID TEAM = UUID.randomUUID();

    private static PolicyValue at(UUID scope, String... models) {
        return new PolicyValue(UUID.randomUUID(), scope, PolicySubject.SCOPE, null,
                PolicyKey.ALLOWED_MODELS, Set.of(models));
    }

    @Test
    @DisplayName("intersection down the path, root first; every speaking level restricts")
    void intersects() {
        var effective = PolicyComposer.intersect(List.of(
                at(TENANT, "gpt-4o", "claude-sonnet-4", "llama3"),
                at(TEAM, "gpt-4o", "claude-sonnet-4")));
        assertThat(effective.value()).containsExactlyInAnyOrder("gpt-4o", "claude-sonnet-4");
        assertThat(effective.restricting()).containsExactly(TENANT, TEAM);
        assertThat(effective.conflictEmpty()).isFalse();
    }

    @Test
    @DisplayName("provenance is per level: binding means it removed something")
    void provenancePerLevel() {
        var effective = PolicyComposer.intersect(List.of(
                at(TENANT, "gpt-4o", "llama3"),
                at(TEAM, "gpt-4o")));
        assertThat(effective.levels()).hasSize(2);
        assertThat(effective.levels().get(0).binding()).isFalse();   // first speaker seeds
        assertThat(effective.levels().get(1).binding()).isTrue();
        assertThat(effective.levels().get(1).removed()).containsExactly("llama3");
    }

    @Test
    @DisplayName("an all-silent path is unrestricted - an absent value, not an empty set")
    void allSilentIsUnrestricted() {
        var effective = PolicyComposer.intersect(List.of());
        assertThat(effective.unrestricted()).isTrue();
        assertThat(effective.value()).isNull();
        assertThat(effective.conflictEmpty()).isFalse();
    }

    @Test
    @DisplayName("disjoint levels compose to a flagged conflict, not a silent nothing")
    void conflictEmptyIsFlagged() {
        var effective = PolicyComposer.intersect(List.of(
                at(TENANT, "gpt-4o"),
                at(TEAM, "llama3")));
        assertThat(effective.value()).isEmpty();
        assertThat(effective.unrestricted()).isFalse();
        assertThat(effective.conflictEmpty()).isTrue();
        assertThat(effective.levels().get(1).removed()).containsExactly("gpt-4o");
    }

    // NOTE, not a test: the composer's mixed-key and wrong-operator guards cannot be
    // exercised while the vocabulary holds exactly one key with exactly one operator - any
    // test would have to fake a second constant, and an enum cannot be faked without
    // reflection games that prove nothing. The guards are defensive walls for the day the
    // vocabulary grows; the slice that adds the second key inherits the obligation to redden
    // them. A vacuous test asserting its own thrown exception was written here first and
    // deleted for being exactly the shape this suite exists to refuse.
}
