package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code usage} strategy ranks by HEADROOM, not by observed throughput.
 *
 * <p>It used to rank by {@code getCurrentTpm()} ascending while its javadoc claimed headroom, so a
 * provider with a 10M TPM limit running at 500k ranked WORSE than one with a 10k limit sitting
 * idle - the strategy sent traffic to the smaller pipe precisely because it was quieter. The
 * correct arithmetic already existed twelve lines away in {@code ProviderHealthRegistry.isAvailable}.
 *
 * <p>Headroom here is ABSOLUTE tokens, not a fraction of the ceiling. The two answer different
 * questions: a fraction says who is closest to being throttled, which is a health question, while
 * routing asks who can absorb this request. By fraction the 10k-limit provider at 100 TPM is
 * 99 percent empty and would keep winning - and would throttle after about eight more requests.
 */
class UsageHeadroomStrategyTest {

    private static ProviderHealthRegistry registryWith(Map<String, RoutingProperties.ProviderRateLimit> limits) {
        RoutingProperties props = new RoutingProperties(
                List.of(), null, Map.of(), null, null, null, false, limits);
        return new ProviderHealthRegistry(props);
    }

    private static RouteCandidate candidate(String provider) {
        return RouteCandidate.of(provider, provider + "-model");
    }

    /**
     * M-USAGE-RANKS-BY-HEADROOM-NOT-THROUGHPUT. The defect, exactly. "big" has a 10,000,000 TPM
     * limit and 500,000 on the clock - 8.5M of headroom. "small" has a 10,000 limit and 100 on the
     * clock - under 9k of headroom. Ranking by raw TPM picks "small" because it is quieter;
     * ranking by headroom picks "big" because it can actually take the traffic.
     */
    @Test
    void M_USAGE_RANKS_BY_HEADROOM_NOT_THROUGHPUT() {
        ProviderHealthRegistry health = registryWith(Map.of(
                "big",   new RoutingProperties.ProviderRateLimit(10_000_000, 0),
                "small", new RoutingProperties.ProviderRateLimit(10_000, 0)));
        health.recordOutbound("big", 250_000, 250_000);   // 500k on a 10M limit
        health.recordOutbound("small", 50, 50);           // 100 on a 10k limit

        RoutingDecision decision = new RateLimitAwareStrategy(health)
                .select(null, List.of(candidate("small"), candidate("big")));

        assertThat(decision.candidate().providerName())
                .as("the provider with more room must win, not the one with less traffic")
                .isEqualTo("big");
    }

    /**
     * M-USAGE-PREFERS-THE-EMPTIER-OF-EQUALS. With identical limits the strategy still does the
     * obvious thing, which is what made the old behaviour look correct in every test that only
     * ever used one limit.
     */
    @Test
    void M_USAGE_PREFERS_THE_EMPTIER_OF_EQUALS() {
        ProviderHealthRegistry health = registryWith(Map.of(
                "busy", new RoutingProperties.ProviderRateLimit(100_000, 0),
                "calm", new RoutingProperties.ProviderRateLimit(100_000, 0)));
        health.recordOutbound("busy", 40_000, 40_000);
        health.recordOutbound("calm", 500, 500);

        assertThat(new RateLimitAwareStrategy(health)
                .select(null, List.of(candidate("busy"), candidate("calm")))
                .candidate().providerName()).isEqualTo("calm");
    }

    /**
     * M-UNLIMITED-PROVIDER-HAS-INFINITE-HEADROOM. The javadoc's second wrong claim was that an
     * unlimited provider "reports 0 TPM and always ranks best" - but getCurrentTpm returns the
     * tally whether or not a limit is configured, so an unlimited provider carrying traffic ranked
     * WORSE than a throttled idle one.
     *
     * <p>Ruled: a provider with no declared limit has INFINITE headroom, because that is what the
     * operator said by not declaring one, and it is the same answer isAvailable already gives (no
     * limit configured returns true). The alternative - treating it as unrankable and excluding it
     * - would exclude every provider in a deployment that declares no limits at all, which is the
     * default configuration.
     */
    @Test
    void M_UNLIMITED_PROVIDER_HAS_INFINITE_HEADROOM() {
        ProviderHealthRegistry health = registryWith(Map.of(
                "capped", new RoutingProperties.ProviderRateLimit(1_000_000, 0)));
        health.recordOutbound("unlimited", 900_000, 0);   // busy, but no declared limit
        health.recordOutbound("capped", 10, 10);          // nearly idle, but capped

        assertThat(new RateLimitAwareStrategy(health)
                .select(null, List.of(candidate("capped"), candidate("unlimited")))
                .candidate().providerName())
                .as("no declared limit means the operator declared no ceiling")
                .isEqualTo("unlimited");
    }

    /**
     * M-USAGE-TIES-KEEP-THE-EARLIER-CANDIDATE. The documented tie-break, preserved: with nothing to
     * choose between them the strategy behaves like priority, which is what makes it safe to
     * configure on a group whose candidates are already in preference order.
     */
    @Test
    void M_USAGE_TIES_KEEP_THE_EARLIER_CANDIDATE() {
        ProviderHealthRegistry health = registryWith(Map.of());

        assertThat(new RateLimitAwareStrategy(health)
                .select(null, List.of(candidate("first"), candidate("second")))
                .candidate().providerName()).isEqualTo("first");
    }
}
