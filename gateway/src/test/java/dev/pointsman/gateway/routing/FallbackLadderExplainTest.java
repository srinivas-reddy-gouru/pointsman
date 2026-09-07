package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link FallbackLadder#explainRungs} — the explain walk shares the live walk's own private rung
 * derivation, so its pins are the ladder's rung semantics restated: rung 1 lists the primary
 * itself (nothing is "attempted" in a hypothesis), 1.5 follows the declared chain transitively
 * with the cycle guard, rung 2 is the family minus what earlier rungs listed (each deployment
 * appears at its FIRST rung only), and a config-forbidden tier rung rides the result with
 * {@code allowed: false} — listed and marked, never hidden. Plus: an explain walk mutates
 * nothing — no breaker, no cooldown, no dispatch.
 */
class FallbackLadderExplainTest {

    private static RegistrySnapshot.ModelEntry entry(String provider, String id,
                                                     String fallback, String family) {
        return new RegistrySnapshot.ModelEntry(provider, id, null, null, null, null,
                Map.of(), fallback, null, List.of(), Lifecycle.ACTIVE, null, null, family, null);
    }

    private static RegistrySnapshot snapshot() {
        Map<String, RegistrySnapshot.ModelEntry> models = new HashMap<>();
        models.put("gpt-4o", entry("openai", "gpt-4o", "gpt-4o-mini", "gpt-4"));
        models.put("gpt-4o-mini", entry("openai", "gpt-4o-mini", "claude-haiku-4-5", "gpt-4"));
        models.put("claude-haiku-4-5", entry("anthropic", "claude-haiku-4-5", null, "claude"));
        models.put("gpt-4-turbo", entry("openai", "gpt-4-turbo", null, "gpt-4"));
        return new RegistrySnapshot(1, models, Map.of(), Map.of(), Map.of());
    }

    private static PipelineContext pipeline(RegistrySnapshot snapshot) {
        var allowSet = new EffectiveAllowSetCalculator(true).compute(
                IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE), snapshot);
        return new PipelineContext(snapshot, allowSet, Requirements.none(), null);
    }

    private static FallbackLadder ladder(boolean tierUp, boolean tierDown) {
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai", Map.of()), new WhenExpressionEvaluator());
        // Arc G added the credential pool to this constructor on main after this branch forked;
        // built the way TestLadders builds it, so the explain view walks the same ladder the
        // router does rather than a differently-constructed one.
        CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
        return new FallbackLadder(resolver, new DeploymentRegistry(),
                CircuitBreakerRegistry.ofDefaults(), cooldown,
                ProviderCredentialPool.deploymentOnly(cooldown),
                5, tierUp, tierDown, 5);
    }

    private static List<FallbackLadder.ExplainRung> explain(FallbackLadder ladder) {
        RegistrySnapshot snap = snapshot();
        RouteCandidate primary = RouteCandidate.of("openai", "gpt-4o");
        ResolvedGroup group = new ResolvedGroup("model:gpt-4o", List.of(primary), null, null, null);
        return ladder.explainRungs(primary, group, pipeline(snap));
    }

    @Test
    @DisplayName("rung 1 lists the primary itself; 1.5 follows the chain; 2 is the family minus earlier rungs")
    void rungSemanticsMatchTheLadders() {
        List<FallbackLadder.ExplainRung> rungs = explain(ladder(true, true));
        assertThat(rungs).hasSize(6);

        assertThat(rungs.get(0).rung()).isEqualTo(1);
        assertThat(rungs.get(0).candidates()).extracting(RouteCandidate::id)
                .as("nothing is 'attempted' in a hypothesis - the primary is listed")
                .contains("openai:gpt-4o");

        assertThat(rungs.get(1).rung()).isEqualTo(FallbackLadder.EXPLICIT);
        assertThat(rungs.get(1).candidates()).extracting(RouteCandidate::model)
                .as("the declared chain, transitively")
                .containsExactly("gpt-4o-mini", "claude-haiku-4-5");

        assertThat(rungs.get(2).rung()).isEqualTo(2);
        assertThat(rungs.get(2).candidates()).extracting(RouteCandidate::model)
                .as("family minus what rungs 1 and 1.5 already listed")
                .containsExactly("gpt-4-turbo");
    }

    @Test
    @DisplayName("a cycle in the declared chain terminates - the explain cannot hang")
    void chainCycleGuarded() {
        Map<String, RegistrySnapshot.ModelEntry> models = new HashMap<>();
        models.put("m1", entry("a", "m1", "m2", null));
        models.put("m2", entry("a", "m2", "m1", null));
        RegistrySnapshot snap = new RegistrySnapshot(1, models, Map.of(), Map.of(), Map.of());
        RouteCandidate primary = RouteCandidate.of("a", "m1");
        List<FallbackLadder.ExplainRung> rungs = ladder(true, true).explainRungs(primary,
                new ResolvedGroup("model:m1", List.of(primary), null, null, null), pipeline(snap));
        assertThat(rungs.get(1).candidates()).extracting(RouteCandidate::model)
                .containsExactly("m2");   // once, not forever
    }

    @Test
    @DisplayName("config-forbidden tier rungs ride the result with allowed:false - listed, never hidden")
    void forbiddenTierRungsAreMarked() {
        List<FallbackLadder.ExplainRung> rungs = explain(ladder(false, false));
        assertThat(rungs.get(4).rung()).isEqualTo(4);
        assertThat(rungs.get(4).allowed()).isFalse();
        assertThat(rungs.get(5).rung()).isEqualTo(5);
        assertThat(rungs.get(5).allowed()).isFalse();
        assertThat(explain(ladder(true, true)).get(4).allowed()).isTrue();
    }

    @Test
    @DisplayName("an explain walk moves no breaker and no cooldown - reading health twice agrees")
    void explainIsReadOnly() {
        FallbackLadder ladder = ladder(true, true);
        explain(ladder);
        explain(ladder);
        assertThat(ladder.breakerState("openai").name()).isEqualTo("CLOSED");
        assertThat(ladder.onCooldown("openai:gpt-4o")).isFalse();
    }
}
