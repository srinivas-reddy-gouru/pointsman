package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CandidateResolver} — group resolution, {@code when:} evaluation, and
 * escalation/downgrade chain traversal.
 */
class CandidateResolverTest {

    private static final WhenExpressionEvaluator WHEN = new WhenExpressionEvaluator();

    private static RoutingProperties.ModelGroup group(String strategy) {
        return new RoutingProperties.ModelGroup(strategy, List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1)));
    }

    private static RoutingProperties.ModelGroup groupWithWhen(String strategy, String when) {
        return new RoutingProperties.ModelGroup(strategy, List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1)), null, when, null);
    }

    private static RoutingProperties.ModelGroup groupWithDescription(String strategy, String description) {
        return new RoutingProperties.ModelGroup(strategy, List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1)), null, null, description);
    }

    @Test
    void resolvesConfiguredGroup() {
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai", Map.of("chat", group("priority"))), WHEN);

        Optional<CandidateResolver.ResolvedGroup> result = resolver.resolve("chat");

        assertThat(result).isPresent();
        assertThat(result.get().name()).isEqualTo("chat");
        assertThat(result.get().strategyName()).isEqualTo("priority");
        assertThat(result.get().candidates()).hasSize(1)
                .first().extracting(RouteCandidate::providerName).isEqualTo("openai");
    }

    @Test
    void returnsEmptyForUnknownModel() {
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai", Map.of()), WHEN);

        assertThat(resolver.resolve("unknown-model")).isEmpty();
    }

    @Test
    void whenConditionMatchesReturnsGroup() {
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai",
                        Map.of("premium", groupWithWhen("priority", "#headers['x-tier'] == 'premium'"))),
                WHEN);

        Optional<CandidateResolver.ResolvedGroup> result = resolver.resolve(
                "premium", Map.of("x-tier", "premium"), "_anon");

        assertThat(result).isPresent();
        assertThat(result.get().name()).isEqualTo("premium");
    }

    @Test
    void whenConditionMismatchReturnsEmpty() {
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai",
                        Map.of("premium", groupWithWhen("priority", "#headers['x-tier'] == 'premium'"))),
                WHEN);

        // Header not present → condition fails → group skipped
        Optional<CandidateResolver.ResolvedGroup> result = resolver.resolve(
                "premium", Map.of(), "_anon");

        assertThat(result).isEmpty();
    }

    @Test
    void resolveWithoutHeadersSkipsWhenEvaluation() {
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai",
                        Map.of("premium", groupWithWhen("priority", "#headers['x-tier'] == 'premium'"))),
                WHEN);

        // No-arg resolve (used in escalation/downgrade path) ignores the when: condition.
        Optional<CandidateResolver.ResolvedGroup> result = resolver.resolve("premium");

        assertThat(result).isPresent();
    }

    @Test
    void groupDescriptionsReturnsOnlyGroupsWithDescriptions() {
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai", Map.of(
                        "chat",  group("priority"),
                        "code",  groupWithDescription("priority", "Handles coding tasks"),
                        "write", groupWithDescription("priority", "Creative writing assistance"))),
                WHEN);

        Map<String, String> descriptions = resolver.groupDescriptions();

        assertThat(descriptions).hasSize(2)
                .containsKey("code").containsKey("write")
                .doesNotContainKey("chat");   // no description
    }

    @Test
    void escalationTargetFindsParentGroup() {
        RoutingProperties.ModelGroup balanced = new RoutingProperties.ModelGroup(
                "priority", List.of(new RoutingProperties.Candidate("anthropic", "claude-haiku", 1)),
                "economy");   // balanced downgrades to economy → economy escalates to balanced
        RoutingProperties.ModelGroup economy = group("priority");

        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai",
                        Map.of("balanced", balanced, "economy", economy)),
                WHEN);

        Optional<CandidateResolver.ResolvedGroup> up = resolver.escalationTarget("economy");
        assertThat(up).isPresent();
        assertThat(up.get().name()).isEqualTo("balanced");
    }
}
