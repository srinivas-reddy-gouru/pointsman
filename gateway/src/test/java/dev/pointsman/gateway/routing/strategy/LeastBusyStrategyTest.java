package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.DeploymentRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link LeastBusyStrategy} — fewest in-flight wins, ties to the earlier candidate. */
class LeastBusyStrategyTest {

    private final DeploymentRegistry registry = new DeploymentRegistry();
    private final LeastBusyStrategy strategy = new LeastBusyStrategy(registry);

    private static final RouteCandidate A = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "_anon");

    @Test
    void routesToTheCandidateWithFewestInFlight() {
        registry.started(A.id());
        registry.started(A.id());   // A = 2 in-flight
        registry.started(B.id());   // B = 1 in-flight

        RoutingDecision d = strategy.select(CTX, List.of(A, B));
        assertThat(d.candidate()).isEqualTo(B);
        assertThat(d.strategy()).isEqualTo("least-busy");
    }

    @Test
    void atEqualLoadKeepsTheEarlierCandidate() {
        // both idle → behaves like priority (index 0)
        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(A);
    }

    @Test
    void releasingLoadShiftsThePreference() {
        registry.started(A.id());
        registry.started(B.id());
        registry.finished(B.id(), 50, true);   // B back to 0, A still 1

        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(B);
    }
}
