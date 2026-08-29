package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * cost-based must not treat an UNPRICED model as free.
 *
 * <p>{@code nz()} at the pricing chokepoint turns a null rate into zero, so an unpriced model
 * ranked cheapest - and because this strategy is deterministic, it took 100 percent of the group's
 * traffic. That is the filed nz() finding arriving at a different gate, and here it is total
 * capture rather than distortion.
 *
 * <p>The admin door already refuses enabling a null-priced model while budget enforcement is on,
 * with the note "set explicit rates (0 for a deliberately free model)". So the vocabulary is
 * settled: <b>0 is free, null is undeclared</b>. A deliberately free local model says 0 and still
 * wins on cost; an unpriced one is not a cost answer at all.
 */
class CostStrategyUnpricedTest {

    private static final PricingProperties.ModelRate CHEAP =
            new PricingProperties.ModelRate(new BigDecimal("0.00015"), new BigDecimal("0.0006"));
    private static final PricingProperties.ModelRate DEAR =
            new PricingProperties.ModelRate(new BigDecimal("0.003"), new BigDecimal("0.015"));
    private static final PricingProperties.ModelRate FREE =
            new PricingProperties.ModelRate(BigDecimal.ZERO, BigDecimal.ZERO);

    private static CostStrategy strategyOver(Map<String, PricingProperties.ModelRate> rates) {
        ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(rates));
        return new CostStrategy(registry, new SimpleMeterRegistry());
    }

    private static RouteCandidate candidate(String model) {
        return RouteCandidate.of("vendor", model);
    }

    /**
     * M-UNPRICED-MODEL-DOES-NOT-WIN-ON-COST. The defect. An unpriced model priced as zero and,
     * because the strategy is deterministic, took the entire group.
     */
    @Test
    void M_UNPRICED_MODEL_DOES_NOT_WIN_ON_COST() {
        CostStrategy strategy = strategyOver(Map.of("priced-cheap", CHEAP, "priced-dear", DEAR));

        RoutingDecision decision = strategy.select(null,
                List.of(candidate("unpriced"), candidate("priced-cheap"), candidate("priced-dear")));

        assertThat(decision.candidate().model())
                .as("an unpriced model is undeclared, not free")
                .isEqualTo("priced-cheap");
    }

    /**
     * M-DECLARED-ZERO-IS-STILL-FREE. The distinction the admin door already draws: a deliberately
     * free model declares 0 and must still win. Dropping every zero-cost candidate would break the
     * local-Ollama case this strategy exists to serve.
     */
    @Test
    void M_DECLARED_ZERO_IS_STILL_FREE() {
        CostStrategy strategy = strategyOver(Map.of("local", FREE, "priced-cheap", CHEAP));

        assertThat(strategy.select(null, List.of(candidate("priced-cheap"), candidate("local")))
                .candidate().model()).isEqualTo("local");
    }

    /**
     * M-ALL-UNPRICED-DEGRADES-IT-DOES-NOT-REFUSE. Ruled: drop unpriced candidates, and when that
     * would empty the set, keep the original list and serve the first.
     *
     * <p>Dropping matches every other narrowing in this gateway - the health filter degrades to the
     * full list rather than failing a request with zero candidates - and refusing would punish a
     * caller for an operator's config gap while another candidate could have served. When NO
     * candidate is priced there is no cost answer to give, so the strategy cannot do its job; it
     * says so loudly and behaves like priority rather than taking the group down.
     */
    @Test
    void M_ALL_UNPRICED_DEGRADES_IT_DOES_NOT_REFUSE() {
        CostStrategy strategy = strategyOver(Map.of());

        assertThat(strategy.select(null, List.of(candidate("a"), candidate("b")))
                .candidate().model())
                .as("no priceable candidate: serve the first, never fail the request")
                .isEqualTo("a");
    }

    /**
     * M-UNPRICED-EXCLUSION-IS-COUNTED. Silent narrowing is how the nz() defect survived. The
     * exclusion carries a counter tagged by model, the shape the refusal-memory slice set with
     * pointsman.limits.model_rule_excluded.
     */
    @Test
    void M_UNPRICED_EXCLUSION_IS_COUNTED() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        CostStrategy strategy = new CostStrategy(
                TestRegistries.ofPricing(new PricingProperties(Map.of("priced-cheap", CHEAP))), meters);

        strategy.select(null, List.of(candidate("unpriced"), candidate("priced-cheap")));

        assertThat(meters.find("pointsman.routing.unpriced_excluded")
                .tag("model", "unpriced").counter()).isNotNull();
    }
}
