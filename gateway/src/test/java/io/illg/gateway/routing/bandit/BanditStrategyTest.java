package io.illg.gateway.routing.bandit;

import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.routing.RoutingOutcome;
import io.illg.gateway.routing.bandit.ThompsonSampling.Beta;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.routing.strategy.RoutingContext;
import io.illg.gateway.routing.strategy.RoutingDecision;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WP3 1b: the bandit samples IN-PROCESS from the parameter snapshot — no policy call, no network,
 * gateway-minted decision ids, and the sampling key riding the decision so rewards self-describe.
 */
class BanditStrategyTest {

    private static final RouteCandidate A = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");

    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "tenant-1",
            List.of(new ChatMessage("user", "Hello, how are you?")));

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry parameters =
            new BanditParametersRegistry(mock(PolicyClient.class), meters);
    private final BanditStrategy strategy =
            new BanditStrategy(parameters, new WeightedRandomStrategy(), meters);

    private double defaultPriorsCount() {
        return meters.counter("gateway.bandit.default_priors.decisions").count();
    }

    // ── In-process sampling under published parameters ────────────────────────

    @Test
    void selectsTheDominantArmUnderPublishedPosteriors() {
        // Beta(999,1) vs Beta(1,999): P(B\u2019s draw beating A\u2019s) is astronomically small.
        parameters.swap(new BanditParameters(7, Map.of(
                "tenant-1:chat", Map.of(A.id(), new Beta(999, 1), B.id(), new Beta(1, 999))),
                System.currentTimeMillis()));

        for (int i = 0; i < 20; i++) {
            RoutingDecision decision = strategy.select(CTX, List.of(A, B));
            assertThat(decision.candidate()).isEqualTo(A);
            assertThat(decision.strategy()).isEqualTo(BanditStrategy.NAME);
            assertThat(decision.decisionId()).isNotNull();          // gateway-minted
            assertThat(decision.samplingKey()).isEqualTo("tenant-1:chat");
        }
        assertThat(defaultPriorsCount()).isZero();                  // published key -> not a default
    }

    @Test
    void decisionIdsAreMintedFreshPerDecision() {
        parameters.swap(new BanditParameters(1, Map.of(
                "tenant-1:chat", Map.of(A.id(), new Beta(9, 1), B.id(), new Beta(1, 9))),
                System.currentTimeMillis()));
        String first  = strategy.select(CTX, List.of(A, B)).decisionId();
        String second = strategy.select(CTX, List.of(A, B)).decisionId();
        assertThat(first).isNotEqualTo(second);
    }

    // ── Cold start: parameters absent is the sampler\u2019s own Beta(1,1) prior ───

    @Test
    void samplesUnderUniformPriorsWhenNothingEverPublished() {
        RoutingDecision decision = strategy.select(CTX, List.of(A, B));   // no swap: snapshot null

        assertThat(List.of(A, B)).contains(decision.candidate());
        assertThat(decision.strategy()).isEqualTo(BanditStrategy.NAME);   // still THE bandit path
        // The 1b behavior change, pinned: cold-start decisions are reward-correlatable too —
        // learning bootstraps from them (Beta(1,1) is the learner\u2019s own cold-start prior).
        assertThat(RoutingOutcome.from(decision, 1L).decisionId()).isNotNull();
        assertThat(decision.samplingKey()).isEqualTo("tenant-1:chat");
        assertThat(defaultPriorsCount()).isEqualTo(1.0);   // the quiet seam 1c makes loud
    }

    @Test
    void unpublishedKeyCountsAsDefaultPriorsEvenWithASnapshotPresent() {
        parameters.swap(new BanditParameters(3, Map.of(
                "OTHER-tenant:chat", Map.of(A.id(), new Beta(5, 5))), System.currentTimeMillis()));

        strategy.select(CTX, List.of(A, B));

        assertThat(defaultPriorsCount()).isEqualTo(1.0);
    }

    @Test
    void classifierDrivesTheSamplingKey() {
        RoutingContext codeCtx = RoutingContext.of("chat-smart", "tenant-1",
                List.of(new ChatMessage("user", "Write a function to sort a list")));

        RoutingDecision decision = strategy.select(codeCtx, List.of(A, B));

        assertThat(decision.samplingKey()).isEqualTo("tenant-1:code");
    }

    // ── The 1a fallback seam, intact ──────────────────────────────────────────

    @Test
    void unexpectedInternalErrorFallsBackToWeightedRandom() {
        BanditParametersRegistry broken = mock(BanditParametersRegistry.class);
        when(broken.current()).thenThrow(new IllegalStateException("boom"));
        BanditStrategy failing = new BanditStrategy(broken, new WeightedRandomStrategy(), meters);

        RoutingDecision decision = failing.select(CTX, List.of(A, B));

        assertThat(List.of(A, B)).contains(decision.candidate());
        assertThat(decision.strategy()).isEqualTo("weighted-random");
        // Fallback decisions still carry NO reward-correlatable id — the 1a seam, unchanged.
        assertThat(RoutingOutcome.from(decision, 1L).decisionId()).isNull();
    }

    @Test
    void strategyNameIsBandit() {
        assertThat(strategy.name()).isEqualTo("bandit");
    }
}
