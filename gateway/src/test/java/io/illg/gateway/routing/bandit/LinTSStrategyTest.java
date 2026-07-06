package io.illg.gateway.routing.bandit;

import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.routing.RoutingOutcome;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.routing.strategy.RoutingContext;
import io.illg.gateway.routing.strategy.RoutingDecision;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * R5 acceptance 1 at the strategy level: LinTS explores stochastically over comparable arms,
 * carries the 1c provenance vocabulary (posterior vs uniform_prior cold start), mints
 * reward-correlatable ids, and is pure opt-in.
 */
class LinTSStrategyTest {

    private static final RouteCandidate A = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private static final RoutingContext CTX = RoutingContext.of("chat-lints", "tenant-1",
            List.of(new ChatMessage("user", "Hello, how are you?")));

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry parameters =
            new BanditParametersRegistry(mock(PolicyClient.class), meters);
    private final LinTSStrategy strategy =
            new LinTSStrategy(parameters, new WeightedRandomStrategy(), meters, null, 0.5, 0.5);

    @Test
    void coldStartSamplesThePriorWithUniformPriorProvenance() {
        Set<String> picked = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            RoutingDecision d = strategy.select(CTX, List.of(A, B));
            picked.add(d.candidate().id());
            assertThat(d.strategy()).isEqualTo("lints");
            assertThat(d.provenance()).isEqualTo(BanditStrategy.PROVENANCE_UNIFORM_PRIOR);
            assertThat(d.samplingKey()).isEqualTo("tenant-1:chat");
            // Reward-correlatable: LinTS is a learning strategy — rewards must flow (R5).
            assertThat(RoutingOutcome.from(d, 1L).decisionId()).isNotNull();
        }
        // θ̂=0, L=I prior → pure noise → both arms genuinely sampled (stochastic exploration).
        assertThat(picked).containsExactlyInAnyOrder(A.id(), B.id());
    }

    @Test
    void publishedStateFlipsProvenanceToPosteriorAndStillExplores() {
        // Published LinTS state: A moderately better than B on every dimension, modest evidence.
        double[][] identity = LinTSSampling.Arm.prior(5).chol();
        parameters.swap(new BanditParameters(3, Map.of(), System.currentTimeMillis(), Map.of(
                "tenant-1:chat", Map.of(
                        A.id(), new LinTSSampling.Arm(new double[]{0.4, 0, 0, 0, 0.4}, identity),
                        B.id(), new LinTSSampling.Arm(new double[]{0.2, 0, 0, 0, 0.2}, identity)))));

        int aPicks = 0;
        Set<String> picked = new HashSet<>();
        for (int i = 0; i < 300; i++) {
            RoutingDecision d = strategy.select(CTX, List.of(A, B));
            assertThat(d.provenance()).isEqualTo(BanditStrategy.PROVENANCE_POSTERIOR);
            picked.add(d.candidate().id());
            if (d.candidate().equals(A)) {
                aPicks++;
            }
        }
        assertThat(aPicks).isGreaterThan(160);                  // the better arm dominates…
        assertThat(picked).contains(B.id());                    // …but LinTS still explores B
    }
}
