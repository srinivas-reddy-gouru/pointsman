package dev.pointsman.gateway.routing.strategy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests for the routing strategy ladder ({@link RoutingStrategy} implementations + registry). */
class RoutingStrategyTest {

    private final RouteCandidate a = RouteCandidate.of("openai", "gpt-4o-mini");
    private final RouteCandidate b = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private final RouteCandidate c = RouteCandidate.of("ollama", "llama3.3");
    private final List<RouteCandidate> candidates = List.of(a, b, c);
    private final RoutingContext ctx = RoutingContext.of("chat-smart", "_anon");

    // ── value types ──────────────────────────────────────────────────────────────

    @Test
    void candidateCoercesNonPositiveWeightToOne() {
        assertThat(RouteCandidate.of("openai", "gpt-4o-mini", 0).weight()).isEqualTo(1);
        assertThat(RouteCandidate.of("openai", "gpt-4o-mini", -5).weight()).isEqualTo(1);
        assertThat(RouteCandidate.of("openai", "gpt-4o-mini").id()).isEqualTo("openai:gpt-4o-mini");
    }

    @Test
    void decisionCarriesCandidateStrategyAndUniqueId() {
        RoutingDecision d1 = RoutingDecision.of(a, "priority");
        RoutingDecision d2 = RoutingDecision.of(a, "priority");
        assertThat(d1.candidate()).isEqualTo(a);
        assertThat(d1.strategy()).isEqualTo("priority");
        assertThat(d1.decisionId()).isNotBlank().isNotEqualTo(d2.decisionId());
    }

    // ── strategies ───────────────────────────────────────────────────────────────

    @Test
    void priorityAlwaysPicksTheFirstCandidate() {
        PriorityStrategy s = new PriorityStrategy();
        IntStream.range(0, 20).forEach(i ->
                assertThat(s.select(ctx, candidates).candidate()).isEqualTo(a));
        assertThat(s.select(ctx, candidates).strategy()).isEqualTo("priority");
    }

    @Test
    void randomAlwaysReturnsAMemberCandidate() {
        RandomStrategy s = new RandomStrategy();
        IntStream.range(0, 100).forEach(i ->
                assertThat(candidates).contains(s.select(ctx, candidates).candidate()));
    }

    @Test
    void roundRobinRotatesThroughCandidates() {
        RoundRobinStrategy s = new RoundRobinStrategy();
        List<RouteCandidate> picks = IntStream.range(0, 6)
                .mapToObj(i -> s.select(ctx, candidates).candidate())
                .toList();
        assertThat(picks).containsExactly(a, b, c, a, b, c);
    }

    @Test
    void weightedRandomRespectsWeightsRoughly() {
        RouteCandidate heavy = RouteCandidate.of("openai", "gpt-4o-mini", 9);
        RouteCandidate light = RouteCandidate.of("ollama", "llama3.3", 1);
        WeightedRandomStrategy s = new WeightedRandomStrategy();

        long heavyHits = IntStream.range(0, 2000)
                .filter(i -> s.select(ctx, List.of(heavy, light)).candidate().equals(heavy))
                .count();
        // Expected ~1800/2000; a loose lower bound that is statistically impossible to flake.
        assertThat(heavyHits).isGreaterThan(1500L);
    }

    @Test
    void weightedRandomWithSingleCandidateAlwaysPicksIt() {
        WeightedRandomStrategy s = new WeightedRandomStrategy();
        assertThat(s.select(ctx, List.of(a)).candidate()).isEqualTo(a);
    }

    // ── registry ─────────────────────────────────────────────────────────────────

    private RoutingStrategyRegistry registry(String defaultName) {
        return new RoutingStrategyRegistry(
                List.of(new PriorityStrategy(), new RandomStrategy(),
                        new RoundRobinStrategy(), new WeightedRandomStrategy()),
                defaultName);
    }

    @Test
    void registryResolvesByNameAndFallsBackToDefault() {
        RoutingStrategyRegistry reg = registry("priority");
        assertThat(reg.get("round-robin").name()).isEqualTo("round-robin");
        assertThat(reg.getDefault().name()).isEqualTo("priority");
        assertThat(reg.get(null).name()).isEqualTo("priority");        // null → default
        // Unknown → default is now DEFENCE IN DEPTH only: construction refuses an unknown name
        // before any request reaches here (RoutingStrategyVocabularyTest). This branch stays
        // reachable for a name that is legal but whose bean is absent - the flag-gated case.
        assertThat(reg.get("does-not-exist").name()).isEqualTo("priority");
    }

    /** MOVER: this asserted that a nonexistent default silently became weighted-random. That
     *  silence is the defect - a typo in default-strategy applies to every group that omits one -
     *  so it now refuses at construction and names the legal set. The fallback it used to assert
     *  survives for the case that deserves it: a LEGAL name whose bean is flag-gated off. */
    @Test
    void registryRefusesAnUnknownConfiguredDefault() {
        assertThatThrownBy(() -> registry("nonexistent-default"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-strategy")
                .hasMessageContaining("nonexistent-default");
    }

    @Test
    void registryFallsBackToWeightedRandomWhenTheDefaultIsFlagGatedOff() {
        // "bandit" is legal config but its bean is absent here - degrade, never refuse.
        assertThat(registry("bandit").getDefault().name()).isEqualTo("weighted-random");
    }

    @Test
    void allStrategiesHaveDistinctNames() {
        RoutingStrategyRegistry reg = registry("priority");
        // build a name set indirectly by resolving each known name
        Map<String, String> names = Map.of(
                "priority", reg.get("priority").name(),
                "random", reg.get("random").name(),
                "round-robin", reg.get("round-robin").name(),
                "weighted-random", reg.get("weighted-random").name());
        names.forEach((requested, resolved) -> assertThat(resolved).isEqualTo(requested));
    }

    /** v1 qualification Q01.03 (24 September 2026): startup names each group that will route with the default because
     *  its legal strategy is flag-gated off; a group whose strategy is registered is not reported. */
    @Test
    void registryReportsGroupsWhoseStrategyIsFlagGatedOff() {
        var candidates = List.of(new dev.pointsman.gateway.config.RoutingProperties.Candidate("openai", "gpt-4o-mini", 1));
        var routing = new dev.pointsman.gateway.config.RoutingProperties(List.of(), "openai", Map.of(
                "arena", new dev.pointsman.gateway.config.RoutingProperties.ModelGroup("bandit", candidates),
                "steady", new dev.pointsman.gateway.config.RoutingProperties.ModelGroup("priority", candidates),
                "plain", new dev.pointsman.gateway.config.RoutingProperties.ModelGroup(null, candidates)));
        RoutingStrategyRegistry reg = new RoutingStrategyRegistry(
                List.of(new PriorityStrategy(), new WeightedRandomStrategy()), "weighted-random", routing);
        assertThat(reg.degradedGroups()).containsExactly(Map.entry("arena", "bandit"));
        assertThat(reg.get("bandit").name()).isEqualTo("weighted-random");
        assertThat(registry("priority").degradedGroups()).isEmpty();
    }
}
