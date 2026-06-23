package io.illg.gateway.routing.strategy;

import io.illg.gateway.routing.DeploymentRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link LatencyStrategy} — lowest EWMA latency wins, with cold-start probing. */
class LatencyStrategyTest {

    private final DeploymentRegistry registry = new DeploymentRegistry();
    private final LatencyStrategy strategy = new LatencyStrategy(registry);

    private static final RouteCandidate A = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "_anon");

    @Test
    void probesAnUnmeasuredCandidateBeforeAMeasuredOne() {
        registry.finished(A.id(), 100, true);   // A measured fast; B never measured

        // B must be probed so it earns a sample, rather than A herding all traffic.
        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(B);
    }

    @Test
    void picksTheLowestLatencyWhenAllMeasured() {
        registry.finished(A.id(), 500, true);
        registry.finished(B.id(), 100, true);

        RoutingDecision d = strategy.select(CTX, List.of(A, B));
        assertThat(d.candidate()).isEqualTo(B);
        assertThat(d.strategy()).isEqualTo("latency");
    }

    @Test
    void equalLatencyKeepsTheEarlierCandidate() {
        registry.finished(A.id(), 100, true);
        registry.finished(B.id(), 100, true);

        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(A);
    }

    @Test
    void aFastFailureDoesNotMakeACandidateLookFastest() {
        registry.finished(A.id(), 500, true);    // A genuinely slow but working
        registry.started(B.id());
        registry.finished(B.id(), 5, false);     // B failed in 5ms — must NOT count as latency

        // B has no successful sample → it gets probed (empty latency), not chosen for being "fast".
        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(B);
        // And once B succeeds slowly, A (500) still beats B (900).
        registry.finished(B.id(), 900, true);
        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(A);
    }
}
