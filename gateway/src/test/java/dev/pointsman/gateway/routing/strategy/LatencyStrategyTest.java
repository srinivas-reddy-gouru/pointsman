package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.DeploymentRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link LatencyStrategy} — Peak EWMA + buffer zone + random pick.
 *
 * <p>Buffer multiplier is fixed at 1.5 in all tests (threshold = minScore × 2.5).
 */
class LatencyStrategyTest {

    private static final double BUFFER = 1.5;

    private final DeploymentRegistry registry = new DeploymentRegistry();
    private final LatencyStrategy strategy = new LatencyStrategy(registry, BUFFER);

    private static final RouteCandidate A = RouteCandidate.of("openai",    "gpt-4o-mini");
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private static final RouteCandidate C = RouteCandidate.of("ollama",    "llama3");
    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "_anon");

    // ── Cold-start probing ────────────────────────────────────────────────────

    @Test
    void probesAnUnmeasuredCandidateBeforeAMeasuredOne() {
        registry.finished(A.id(), 100, true);   // A measured; B never measured

        // B must be probed before greedy scoring kicks in.
        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(B);
    }

    @Test
    void aFastFailureDoesNotMakeACandidateLookFast() {
        registry.finished(A.id(), 500, true);
        registry.started(B.id());
        registry.finished(B.id(), 5, false);    // fast failure — must NOT become a latency sample

        // B still has no successful sample → it is probed, not scored.
        assertThat(strategy.select(CTX, List.of(A, B)).candidate()).isEqualTo(B);
    }

    // ── Buffer zone: genuinely slow provider excluded ─────────────────────────

    @Test
    void genuinelySlowerCandidateIsExcludedFromPool() {
        // A=100ms, B=900ms. minScore=100, threshold=100×2.5=250. B(900) > 250 → excluded.
        registry.finished(A.id(), 100, true);
        registry.finished(B.id(), 900, true);

        // Pool = {A} only — must hold across many calls.
        Set<RouteCandidate> seen = selectMany(50, List.of(A, B));
        assertThat(seen).containsOnly(A);
        assertThat(strategy.select(CTX, List.of(A, B)).strategy()).isEqualTo("latency-based");
    }

    @Test
    void closeLatencyCandidatesShareLoad() {
        // A=100ms, B=110ms. minScore=100, threshold=250. Both ≤ 250 → pool = {A, B}.
        registry.finished(A.id(), 100, true);
        registry.finished(B.id(), 110, true);

        // Both candidates must appear across enough calls (P(miss) = 0.5^50 ≈ 0).
        Set<RouteCandidate> seen = selectMany(50, List.of(A, B));
        assertThat(seen).containsExactlyInAnyOrder(A, B);
    }

    // ── Peak EWMA: in-flight penalty ──────────────────────────────────────────

    @Test
    void overloadedFastProviderLosesToIdleSlowerOne() {
        // A fast (100ms) but 5 in-flight: peakScore = 100 × 6 = 600.
        // B slower (200ms) but idle:      peakScore = 200 × 1 = 200.
        // minScore=200, threshold=500. A(600) > 500 → excluded. Only B in pool.
        registry.finished(A.id(), 100, true);
        registry.finished(B.id(), 200, true);
        for (int i = 0; i < 5; i++) registry.started(A.id());

        Set<RouteCandidate> seen = selectMany(20, List.of(A, B));
        assertThat(seen).containsOnly(B);
    }

    @Test
    void inFlightPenaltyDoesNotExcludeWhenBothAreLoaded() {
        // A=100ms, 2 in-flight → peakScore=300. B=110ms, 2 in-flight → peakScore=330.
        // minScore=300, threshold=750. Both ≤ 750 → pool = {A, B}.
        registry.finished(A.id(), 100, true);
        registry.finished(B.id(), 110, true);
        for (int i = 0; i < 2; i++) { registry.started(A.id()); registry.started(B.id()); }

        Set<RouteCandidate> seen = selectMany(50, List.of(A, B));
        assertThat(seen).containsExactlyInAnyOrder(A, B);
    }

    @Test
    void threeWayPoolWithOnePoorCandidate() {
        // A=100ms, B=120ms, C=800ms. minScore=100, threshold=250.
        // A(100) ✓  B(120) ✓  C(800) ✗ → pool = {A, B}.
        registry.finished(A.id(), 100, true);
        registry.finished(B.id(), 120, true);
        registry.finished(C.id(), 800, true);

        Set<RouteCandidate> seen = selectMany(50, List.of(A, B, C));
        assertThat(seen).containsExactlyInAnyOrder(A, B);
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private Set<RouteCandidate> selectMany(int n, List<RouteCandidate> candidates) {
        return IntStream.range(0, n)
                .mapToObj(i -> strategy.select(CTX, candidates).candidate())
                .collect(Collectors.toSet());
    }
}
