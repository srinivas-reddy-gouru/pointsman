package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The bandit's objective (16 Oct 2026): {@code strategy: bandit} is generic - any group, the blended reward, exactly as
 * before - and a group may choose {@code objective: cost}, which hands its filtered members to the in-process cost
 * sampler (lowest sampled cost per completed call, started from declared prices, no learner traffic).
 */
class BanditCostObjectiveTest {

    static final RouteCandidate CHEAP = RouteCandidate.of("v", "cheap");
    static final RouteCandidate DEAR = RouteCandidate.of("v", "dear");
    static final List<ChatMessage> MSGS = List.of(new ChatMessage("user", "Summarise this paragraph for me please."));

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final BanditParametersRegistry parameters = new BanditParametersRegistry(mock(PolicyClient.class), meters);
    final BanditStrategy bandit = new BanditStrategy(parameters, new WeightedRandomStrategy(), meters, null,
            new ExplorationProperties(0.0, null), 0.5);
    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap", new PricingProperties.ModelRate(new BigDecimal("0.00025"), new BigDecimal("0.002")),
            "dear", new PricingProperties.ModelRate(new BigDecimal("0.001"), new BigDecimal("0.005")))));
    final RandomGenerator rng = java.util.random.RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(20261016L);
    final QualityCostSelector sampler = new QualityCostSelector(meters, () -> rng);

    static RoutingContext ctx(String group) {
        return RoutingContext.of(group, "tenant-1", MSGS, null, group);
    }

    void objectives(String costGroup) {
        bandit.setCostObjective(sampler, g -> g.equals(costGroup) ? "cost" : null, registry::snapshot);
    }

    @Test
    void anObjectiveCostGroupIsDecidedByTheCostSamplerAndNeverTalksToTheLearner() {
        objectives("g-cost");
        int cheap = 0;
        for (int i = 0; i < 200; i++) {
            RoutingDecision d = bandit.select(ctx("g-cost"), List.of(DEAR, CHEAP));
            assertThat(d.strategy()).isEqualTo(BanditStrategy.NAME);
            assertThat(d.provenance()).isEqualTo(BanditStrategy.PROVENANCE_COST);
            assertThat(d.samplingKey()).isNull();
            assertThat(d.constraint()).isInstanceOf(CostObjectiveScope.class);
            CostObjectiveScope s = (CostObjectiveScope) d.constraint();
            assertThat(s.scope()).isEqualTo("group|tenant-1|g-cost");
            assertThat(s.candidates()).containsExactly(DEAR, CHEAP);   // arms, not model names (F2)
            assertThat(s.permits(RouteCandidate.of("anything", "else"))).isTrue();   // restricts nothing
            assertThat(RoutingOutcome.learned(d)).isFalse();
            assertThat(RoutingOutcome.from(d, 0L).decisionId()).isNull();          // no reward, no X-Decision-Id
            if (d.candidate().equals(CHEAP)) cheap++;
        }
        // day one = declared prices, with the prior's deliberate probe: at a 2.5x price ratio the dearer member is still
        // tried ~10% of the time (that probe is how a drifted ranking is noticed)
        assertThat(cheap / 200.0).isBetween(0.8, 0.98);
        assertThat(meters.counter("gateway.bandit.decisions", "provenance", "cost").count()).isEqualTo(200.0);
    }

    @Test
    void itLearnsFromObservedCostAndLeavesAModelWhoseBillOutgrowsItsPrice() {
        objectives("g-cost");
        String scope = CostObjectiveScope.scopeOf("tenant-1", "g-cost");
        for (int i = 0; i < 80; i++) {   // "cheap" now writes 20x as much; "dear" answers briefly
            sampler.servedIn(scope, List.of(CHEAP, DEAR), CHEAP, new Usage(10, 5000, 5010), registry.snapshot(), 10);
            sampler.servedIn(scope, List.of(CHEAP, DEAR), DEAR, new Usage(10, 50, 60), registry.snapshot(), 10);
        }
        int dear = 0;
        for (int i = 0; i < 200; i++) {
            if (bandit.select(ctx("g-cost"), List.of(DEAR, CHEAP)).candidate().equals(DEAR)) dear++;
        }
        assertThat(dear / 200.0).isGreaterThan(0.9);
        // another group, or the same group for another tenant, has its own state
        assertThat(sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-2", "g-cost"))).isEmpty();
    }

    @Test
    void withoutAnObjectiveTheBanditIsExactlyTheBalancedBanditItWasBefore() {
        objectives("g-cost");
        RoutingDecision d = bandit.select(ctx("g-other"), List.of(DEAR, CHEAP));
        assertThat(d.provenance()).isIn(BanditStrategy.PROVENANCE_POSTERIOR, BanditStrategy.PROVENANCE_UNIFORM_PRIOR);
        assertThat(d.samplingKey()).isEqualTo("tenant-1:summarize|ls=ts2");
        assertThat(d.constraint()).isNull();
        assertThat(RoutingOutcome.learned(d)).isTrue();
    }

    @Test
    void anObjectiveCostGroupWithoutTheSamplerFallsBackToBalancedAndCountsIt() {
        bandit.setCostObjective(null, g -> "cost", registry::snapshot);
        RoutingDecision d = bandit.select(ctx("g-cost"), List.of(DEAR, CHEAP));
        assertThat(d.samplingKey()).isNotNull();
        assertThat(meters.counter("gateway.bandit.cost_objective_unavailable").count()).isEqualTo(1.0);
    }

    @Test
    void theObjectiveVocabularyIsClosedAndAppliesOnlyToTheBandit() {
        List<RoutingProperties.Candidate> c = List.of();
        assertThat(new RoutingProperties.ModelGroup("bandit", c, null, null, null, null, null, null).objectiveOrDefault())
                .isEqualTo("balanced");
        assertThat(new RoutingProperties.ModelGroup("bandit", c, null, null, null, null, null, "cost").objectiveOrDefault())
                .isEqualTo("cost");
        assertThatThrownBy(() -> new RoutingProperties.ModelGroup("bandit", c, null, null, null, null, null, "fastest"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not one of [balanced, cost]");
        assertThatThrownBy(() -> new RoutingProperties.ModelGroup("weighted-random", c, null, null, null, null, null, "cost"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only to strategy: bandit");
    }
}
