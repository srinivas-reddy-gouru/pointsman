package dev.pointsman.loadtest;

import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sanity gates of the overhead benchmark, pinned (September 2026 review, F06 and F07).
 * Inverted from the reviewer's BenchmarkGateProbe, which recorded both defects as passing:
 * a leg of 100 successes and 900 transport failures passed the success gate at a p99 of one
 * millisecond (the denominator was the histogram, which transport failures never entered), and a
 * "miss" leg served entirely from L2 passed as misses (there was no miss gate at all).
 */
class OverheadGatesTest {

    private static Histogram samples(int n) {
        Histogram h = new Histogram(60_000_000L, 3);
        for (int i = 0; i < n; i++) {
            h.recordValue(1000);
        }
        return h;
    }

    private static Map<String, AtomicLong> of(String key, long n) {
        return Map.of(key, new AtomicLong(n));
    }

    /** A leg whose {@code ok} responses completed 2xx and whose {@code failed} attempts never
     *  produced a response: the population the old gate could not see. */
    private static OverheadScenario.Leg withTransportFailures(long ok, long failed) {
        return new OverheadScenario.Leg("leg", samples((int) ok),
                Map.of(200, new AtomicLong(ok), -1, new AtomicLong(failed)),
                of("MISS", ok), of("consulted", ok),
                new OverheadScenario.Attempts(ok + failed, ok + failed, ok, failed, 0, 0),
                Map.of(), Map.of());
    }

    private static OverheadScenario.Leg missLeg(long n, String xCache, String semantic) {
        return new OverheadScenario.Leg("miss leg", samples((int) n),
                Map.of(200, new AtomicLong(n)), of(xCache, n), of(semantic, n),
                OverheadScenario.Attempts.allCompleted(n), Map.of(), Map.of());
    }

    // -- F06: the denominator is every attempt -----------------------------------------

    @Test
    @DisplayName("F06: 100 successes and 900 transport failures FAIL the success gate")
    void transportFailuresCountAgainstTheRun() {
        assertThat(OverheadScenario.sane(withTransportFailures(100, 900))).isFalse();
    }

    @ParameterizedTest(name = "{0} percent injected failures fail the published 99.9 percent criterion")
    @ValueSource(ints = {1, 10, 90})
    void injectedFailuresFailThePublishedCriterion(int failurePercent) {
        long total = 10_000;
        long failed = total * failurePercent / 100;
        assertThat(OverheadScenario.sane(withTransportFailures(total - failed, failed))).isFalse();
    }

    @Test
    @DisplayName("a leg where every attempt completed 2xx passes, and integer division cannot lend it a request")
    void aCleanLegPassesAndOneFailureInAThousandDoesNot() {
        assertThat(OverheadScenario.sane(withTransportFailures(1000, 0))).isTrue();
        // 999/1000 is exactly the threshold; 998/1000 is below it. The old comparison
        // (ok >= sent * 999 / 1000) floored the product, so a 1999-request leg passed with
        // 1996 successes (1996 >= 1996) where 99.9% demands 1997: the floor lent a request.
        assertThat(OverheadScenario.sane(withTransportFailures(999, 1))).isTrue();
        assertThat(OverheadScenario.sane(withTransportFailures(998, 2))).isFalse();
    }

    @Test
    @DisplayName("an attempt still outstanding at the drain deadline, or a tick the generator dropped, counts against the run")
    void outstandingAndDroppedAttemptsCount() {
        OverheadScenario.Leg outstanding = new OverheadScenario.Leg("leg", samples(990),
                Map.of(200, new AtomicLong(990)), of("MISS", 990), of("consulted", 990),
                new OverheadScenario.Attempts(1000, 1000, 990, 0, 0, 10), Map.of(), Map.of());
        assertThat(OverheadScenario.sane(outstanding)).isFalse();
        OverheadScenario.Leg dropped = new OverheadScenario.Leg("leg", samples(990),
                Map.of(200, new AtomicLong(990)), of("MISS", 990), of("consulted", 990),
                new OverheadScenario.Attempts(1000, 990, 990, 0, 0, 0), Map.of(), Map.of());
        assertThat(dropped.attempts().dropped()).isEqualTo(10);
        assertThat(OverheadScenario.sane(dropped)).isFalse();
    }

    // -- F07: the miss leg has to prove it was misses ------------------------------------

    @Test
    @DisplayName("F07: a miss leg served 100 percent from L2 FAILS the miss gate")
    void aMissLegOfHitsIsNotAMissLeg() {
        assertThat(OverheadScenario.saneMisses(missLeg(100, "HIT-L2", "consulted"), true)).isFalse();
    }

    @Test
    @DisplayName("a miss leg with the expected composition passes, on a cache-on and on a cache-off arm")
    void aRealMissLegPasses() {
        assertThat(OverheadScenario.saneMisses(missLeg(100, "MISS", "consulted"), true)).isTrue();
        assertThat(OverheadScenario.saneMisses(missLeg(100, "MISS", "disabled"), false)).isTrue();
    }

    @Test
    @DisplayName("the semantic header is part of the proof: MISS with the cache bypassed is not a consulted miss, and a cache-off rung must say disabled")
    void theSemanticOutcomeMustMatchTheArm() {
        assertThat(OverheadScenario.saneMisses(missLeg(100, "MISS", "bypassed"), true)).isFalse();
        assertThat(OverheadScenario.saneMisses(missLeg(100, "MISS", "consulted"), false)).isFalse();
    }

    @Test
    @DisplayName("the no-cache leg passes only when the semantic cache reports bypassed")
    void theNoCacheLegMustProveTheBypass() {
        assertThat(OverheadScenario.saneBypass(missLeg(100, "MISS", "bypassed"))).isTrue();
        assertThat(OverheadScenario.saneBypass(missLeg(100, "MISS", "consulted"))).isFalse();
    }

    @Test
    @DisplayName("composition is recorded as one stable, sorted cell for the CSV")
    void compositionIsAStableCell() {
        Map<String, AtomicLong> mixed = Map.of("MISS", new AtomicLong(15000), "HIT-L2", new AtomicLong(3));
        assertThat(OverheadScenario.composition(mixed)).isEqualTo("HIT-L2=3 MISS=15000");
        assertThat(OverheadScenario.composition(null)).isEmpty();
    }

    private static SessionOverheadScenario.SessionLeg sessionLeg(long turns, long nonOk) {
        return new SessionOverheadScenario.SessionLeg("session", samples(1), new AtomicLong(turns),
                new AtomicLong(nonOk), new AtomicLong(), Map.of());
    }

    @Test
    void anEmptySessionWorkloadCannotPass() {
        assertThat(SessionOverheadScenario.sane(sessionLeg(0, 0), 0)).isFalse();
    }

    @Test
    void theSessionSuccessThresholdDoesNotRoundDown() {
        assertThat(SessionOverheadScenario.sane(sessionLeg(1062, 0), 1073)).isFalse();
        assertThat(SessionOverheadScenario.sane(sessionLeg(1063, 0), 1073)).isTrue();
    }

    @Test
    void sessionErrorsAreBoundedByOnePercentOfTheExpectedPopulation() {
        assertThat(SessionOverheadScenario.sane(sessionLeg(1073, 10), 1073)).isTrue();
        assertThat(SessionOverheadScenario.sane(sessionLeg(1073, 11), 1073)).isFalse();
    }

    @Test
    void theChurnRebuildProbeVisitsBothInstancesAndCannotReplayACachedMarker() throws Exception {
        var first = Phase2ChurnScenario.rebuildProbeRequest(9_000_000L);
        var second = Phase2ChurnScenario.rebuildProbeRequest(9_000_001L);
        assertThat(first.uri().toString()).isEqualTo(SoakScenario.GATEWAY_A + "/v1/chat/completions");
        assertThat(second.uri().toString()).isEqualTo(SoakScenario.GATEWAY_B + "/v1/chat/completions");
        assertThat(first.headers().firstValue("X-Cache-Control")).contains("no-cache");
        assertThat(second.headers().firstValue("X-Cache-Control")).contains("no-cache");
    }

}
