package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.config.RoutingProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The strategy name vocabulary, and the two lists that must agree.
 *
 * <p>routing.yml advertised cost, latency, usage and linucb while the registry held cost-based,
 * latency-based, rate-limit-aware and lints. Five of ten documented names resolved to nothing, and
 * an unknown name answered with a WARN and the default - so a group configured
 * {@code strategy: cost} silently got weighted-random for as long as nobody read the boot log.
 */
class RoutingStrategyVocabularyTest {

    private static final List<RoutingStrategy> ALL_BUT_BANDIT = List.of(
            new PriorityStrategy(), new WeightedRandomStrategy(), new RoundRobinStrategy(),
            new RandomStrategy(), new LeastBusyStrategy(null), new CostStrategy(null, new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
            new LatencyStrategy(null, 1.5), new RateLimitAwareStrategy(null));

    private static RoutingProperties routingWith(Map<String, String> groupStrategies) {
        Map<String, RoutingProperties.ModelGroup> groups = groupStrategies.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey,
                        e -> new RoutingProperties.ModelGroup(e.getValue(), List.of())));
        return new RoutingProperties(List.of(), null, groups, null, null, null, false, Map.of());
    }

    /**
     * M-ADVERTISED-STRATEGY-NAMES-RESOLVE. The pin that would have caught this: every name
     * routing.yml advertises to an operator must be legal config. The yaml carries its list on
     * lines marked {@code strategy-names:} precisely so this test can read it - two lists with
     * nothing walking them against each other is what produced the defect.
     */
    @Test
    void M_ADVERTISED_STRATEGY_NAMES_RESOLVE() throws Exception {
        List<String> advertised = advertisedInRoutingYml();

        assertThat(advertised)
                .as("routing.yml must carry its strategy list on 'strategy-names:' lines")
                .isNotEmpty();
        assertThat(advertised).allSatisfy(name -> assertThat(RoutingStrategies.isKnown(name))
                .as("routing.yml advertises '%s' but it is not legal config", name)
                .isTrue());
    }

    /**
     * M-UNKNOWN-STRATEGY-REFUSES-LOUDLY. A typo fails construction of the registry - boot, and
     * every config refresh, since the bean is refresh-scoped. Not a WARN in a boot log: the
     * measured lesson of this program is that a warning nobody greps for is not a signal.
     */
    @Test
    void M_UNKNOWN_STRATEGY_REFUSES_LOUDLY() {
        assertThatThrownBy(() -> new RoutingStrategyRegistry(ALL_BUT_BANDIT, "weighted-random",
                routingWith(Map.of("premium", "cheapest"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("premium")
                .hasMessageContaining("cheapest")
                .hasMessageContaining(CostStrategy.NAME);   // the menu names the real one
    }

    /**
     * M-FLAG-GATED-STRATEGY-IS-NOT-A-TYPO. The one this slice was most likely to get wrong.
     * routing.yml ships a live group configured {@code strategy: bandit}, and the bandit beans are
     * flag-gated - so with the flag off there is no bean, in production and in every Spring context
     * in this estate. That is a DEGRADATION, not a mistake: boot must succeed, and the request path
     * falls back to the default exactly as it did before.
     */
    @Test
    void M_FLAG_GATED_STRATEGY_IS_NOT_A_TYPO() {
        RoutingStrategyRegistry registry = new RoutingStrategyRegistry(
                ALL_BUT_BANDIT, "weighted-random", routingWith(Map.of("test-arena", "bandit")));

        assertThat(registry.get("bandit").name()).isEqualTo(WeightedRandomStrategy.NAME);
        assertThat(RoutingStrategies.isKnown("bandit")).isTrue();
        // ...and the same for lints, the other flag-gated one.
        assertThatCode(() -> new RoutingStrategyRegistry(ALL_BUT_BANDIT, "weighted-random",
                routingWith(Map.of("g", "lints")))).doesNotThrowAnyException();
    }

    /**
     * M-ALIAS-RESOLVES-TO-THE-SAME-BEAN. The advertised name and the bean name are the same
     * strategy, not two. Anything less and the fix would be a second list rather than one.
     */
    @Test
    void M_ALIAS_RESOLVES_TO_THE_SAME_BEAN() {
        RoutingStrategyRegistry registry =
                new RoutingStrategyRegistry(ALL_BUT_BANDIT, "weighted-random", routingWith(Map.of()));

        assertThat(registry.get("cost")).isSameAs(registry.get(CostStrategy.NAME));
        assertThat(registry.get("latency")).isSameAs(registry.get(LatencyStrategy.NAME));
        assertThat(registry.get("usage")).isSameAs(registry.get(RateLimitAwareStrategy.NAME));
    }

    /**
     * M-A-REGISTERED-BEAN-IS-LEGAL-EVEN-IF-UNLISTED. This class's contract is that a new rung is
     * added simply by creating a {@code @Component}, so a custom strategy must not have to appear
     * on a hardcoded list to be configurable. A vocabulary-only check broke exactly that, and the
     * estate caught it: a test registers a deliberately rogue strategy bean and its context
     * stopped booting. The typo case still refuses, because a typo is neither listed nor wired.
     */
    @Test
    void M_A_REGISTERED_BEAN_IS_LEGAL_EVEN_IF_UNLISTED() {
        RoutingStrategy custom = new RoutingStrategy() {
            @Override public String name() { return "house-special"; }
            @Override public RoutingDecision select(RoutingContext c, List<RouteCandidate> cands) {
                return RoutingDecision.of(cands.get(0), name());
            }
        };
        List<RoutingStrategy> withCustom = new java.util.ArrayList<>(ALL_BUT_BANDIT);
        withCustom.add(custom);

        assertThat(RoutingStrategies.isKnown("house-special")).isFalse();   // not on the list
        assertThatCode(() -> new RoutingStrategyRegistry(withCustom, "weighted-random",
                routingWith(Map.of("g", "house-special")))).doesNotThrowAnyException();
        assertThat(new RoutingStrategyRegistry(withCustom, "weighted-random", routingWith(Map.of()))
                .get("house-special")).isSameAs(custom);

        // ...and a typo is still neither listed nor wired, so it still refuses.
        assertThatThrownBy(() -> new RoutingStrategyRegistry(withCustom, "weighted-random",
                routingWith(Map.of("g", "house-speciall")))).isInstanceOf(IllegalStateException.class);
    }

    /**
     * M-LINUCB-IS-NOT-ALIASED. The implemented sampler is Linear Thompson Sampling. Aliasing the
     * yaml's {@code linucb} onto it would document a falsehood about which algorithm runs, so the
     * yaml was corrected instead and the wrong name stays illegal.
     */
    @Test
    void M_LINUCB_IS_NOT_ALIASED() {
        assertThat(RoutingStrategies.isKnown("linucb")).isFalse();
        assertThat(RoutingStrategies.isKnown("lints")).isTrue();
        assertThat(advertisedNamesOrEmpty()).doesNotContain("linucb");
    }

    /**
     * M-DEFAULT-STRATEGY-IS-VALIDATED-TOO. A typo in {@code default-strategy} silently became
     * weighted-random the same way a group's did, and it is worse because it applies to every group
     * that omits one.
     */
    @Test
    void M_DEFAULT_STRATEGY_IS_VALIDATED_TOO() {
        assertThatThrownBy(() -> new RoutingStrategyRegistry(ALL_BUT_BANDIT, "cheapest",
                routingWith(Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-strategy")
                .hasMessageContaining("cheapest");
    }

    // -- reading the yaml's own advertised list --------------------------------

    private static List<String> advertisedInRoutingYml() throws Exception {
        String yml = new String(RoutingStrategyVocabularyTest.class
                .getResourceAsStream("/routing.yml").readAllBytes(), StandardCharsets.UTF_8);
        return yml.lines()
                .filter(l -> l.contains("strategy-names:"))
                .flatMap(l -> java.util.Arrays.stream(
                        l.substring(l.indexOf("strategy-names:") + "strategy-names:".length())
                                .split("\\|")))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static Set<String> advertisedNamesOrEmpty() {
        try {
            return Set.copyOf(advertisedInRoutingYml());
        } catch (Exception e) {
            return Set.of();
        }
    }
}
