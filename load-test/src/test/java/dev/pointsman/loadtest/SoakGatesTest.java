package dev.pointsman.loadtest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Matching accounting is necessary, but an empty or failed workload is not a successful soak.
 *
 * <p><b>Why this fixture builds a COMPLETE run (16 September).</b> {@code Report.pass} grew two gates - resource
 * telemetry coverage, then client-outcome retention - and this fixture supplied neither. The consequences were
 * worse than one red test:
 *
 * <ul>
 *   <li>{@code successfulDrainedTrafficWithMatchingAccountingPasses} went red the moment the telemetry gate
 *       landed, and stayed red through a commit, because only the changed class was ever run and never the
 *       classes that depend on it.</li>
 *   <li>Every negative test here went VACUOUS at the same moment: each asserts {@code pass} is false, and
 *       {@code pass} was false because no scrape had been seeded - not because the workload was empty, or the
 *       requests failed, or the drain was unfinished. They were green and proving nothing, which is the same
 *       defect as the heap test that survived deleting the rule it claimed to pin.</li>
 * </ul>
 *
 * <p>So {@link #completeRunEvidence()} supplies everything a passing run requires, the negative tests assert that
 * the OTHER gates stayed silent, and the two gates get their own tests. A fixture that claims to represent a
 * passing run has to satisfy every condition of passing, and the fix is never to weaken the gate.
 */
class SoakGatesTest {

    private static final String A = "http://localhost:8080";
    private static final String B = "http://localhost:8081";
    /** Four hours at the 15-second cadence: the window the last soak actually measured. */
    private static final long WINDOW = 4 * 60 * 60;
    private static final long EXPECTED = WINDOW / SoakScenario.POLL_INTERVAL_SECONDS;

    @AfterEach
    void clearRunState() {
        SoakScenario.statusCounts.clear();
        SoakScenario.inFlight.set(0);
        // Static state left behind leaks into whatever class surefire runs next, which is how the vacuity above
        // stayed invisible for a whole commit.
        SoakScenario.promScrapeAttempts.clear();
        SoakScenario.promScrapeFailures.clear();
        SoakScenario.promMissing.clear();
        SoakScenario.OutcomeLog.close();
        SoakScenario.OutcomeLog.resetForTest();
    }

    /** Full scrape coverage on both replicas and a retained client side: the evidence a passing run must have. */
    private void completeRunEvidence() {
        SoakScenario.promScrapeAttempts.put(A, new AtomicLong(EXPECTED));
        SoakScenario.promScrapeAttempts.put(B, new AtomicLong(EXPECTED));
        try {
            SoakScenario.OutcomeLog.openAt(Files.createTempFile("soak-gates-outcomes", ".csv"));
            SoakScenario.OutcomeLog.record("lts-t-new-A-1,new,MEASURED,A,1,1,200,(none),yes,MISS,0,no,no,60");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private SoakScenario.Report balancedReport(long successes) {
        completeRunEvidence();
        // The fixture provider bills 35 microdollars per successful response.
        long micros = successes * 35;
        var baseline = new SoakScenario.LedgerSnapshot(0, BigDecimal.ZERO, 0);
        var end = new SoakScenario.LedgerSnapshot(successes, BigDecimal.valueOf(micros, 6), micros);
        // A real window, not EPOCH: the telemetry gate divides it by the poll interval to get expected samples,
        // and against EPOCH that expectation is about 120 million.
        return new SoakScenario.Report(Instant.now().minusSeconds(WINDOW), successes,
                new SoakScenario.DrainResult(true, 10, end), baseline, 0, 0, 0, 0);
    }

    /** 15 September journal smoke: the watchdog aborted a run whose warmup had finished and whose ledger was draining. */
    @Test
    void theProgressWatchdogIgnoresQuietPhasesWithoutScheduledLoad() {
        assertThat(SoakScenario.stalled(false, 600_000, 90)).as("draining after a phase is not a stall").isFalse();
    }

    @Test
    void theProgressWatchdogStopsScheduledLoadThatCompletesNothing() {
        assertThat(SoakScenario.stalled(true, 90_001, 90)).isTrue();
        assertThat(SoakScenario.stalled(true, 90_000, 90)).as("the limit itself is not yet a stall").isFalse();
    }

    @Test
    void emptyWorkloadCannotPassEvenWhenZeroSpendMatches() {
        SoakScenario.Report report = balancedReport(0);
        assertThat(report.pass).isFalse();
        assertThat(report.telemetryProblem).as("must fail for the empty workload, not for missing telemetry").isNull();
        assertThat(report.outcomeProblem).as("must fail for the empty workload, not for missing outcomes").isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 429, 500})
    void failedOrRefusedRequestsCannotHideBehindBalancedSuccessfulRequests(int status) {
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        SoakScenario.statusCounts.put(status, new AtomicLong(900));
        SoakScenario.Report report = balancedReport(100);
        assertThat(report.pass).isFalse();
        assertThat(report.successfulTraffic).as("this is the gate under test").isFalse();
        assertThat(report.telemetryProblem).isNull();
        assertThat(report.outcomeProblem).isNull();
    }

    @Test
    void unfinishedRequestsCannotPassAtTheDrainDeadline() {
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        SoakScenario.inFlight.set(1);
        SoakScenario.Report report = balancedReport(100);
        assertThat(report.pass).isFalse();
        assertThat(report.unfinishedRequests).as("this is the gate under test").isEqualTo(1);
        assertThat(report.telemetryProblem).isNull();
        assertThat(report.outcomeProblem).isNull();
    }

    @Test
    void successfulDrainedTrafficWithMatchingAccountingPasses() {
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        SoakScenario.Report report = balancedReport(100);
        assertThat(report.telemetryProblem).isNull();
        assertThat(report.outcomeProblem).isNull();
        assertThat(report.pass).isTrue();
    }

    // ── the two evidence gates, each pinned on its own ──

    @Test
    void aRunThatMeasuredNoResourcesCannotPass() {
        // Traffic and accounting are untouched; only the resource evidence is missing. The run must not read as
        // though it had all three, because it will be quoted for its resource behaviour.
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        SoakScenario.Report report = balancedReport(100);
        assertThat(report.pass).isTrue();

        SoakScenario.promScrapeAttempts.clear();
        SoakScenario.Report blind = new SoakScenario.Report(Instant.now().minusSeconds(WINDOW), 100,
                new SoakScenario.DrainResult(true, 10,
                        new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500)),
                new SoakScenario.LedgerSnapshot(0, BigDecimal.ZERO, 0), 0, 0, 0, 0);
        assertThat(blind.telemetryProblem).contains("no prometheus scrape was ever attempted");
        assertThat(blind.pass).isFalse();
    }

    @Test
    void aRunThatRetainedNoClientOutcomesCannotPass() {
        // Without the client side there is nothing to join the ledger against - the exact hole that left the
        // +178 and the 252-row difference unresolvable.
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        SoakScenario.promScrapeAttempts.put(A, new AtomicLong(EXPECTED));
        SoakScenario.promScrapeAttempts.put(B, new AtomicLong(EXPECTED));
        SoakScenario.OutcomeLog.resetForTest();

        SoakScenario.Report report = new SoakScenario.Report(Instant.now().minusSeconds(WINDOW), 100,
                new SoakScenario.DrainResult(true, 10,
                        new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500)),
                new SoakScenario.LedgerSnapshot(0, BigDecimal.ZERO, 0), 0, 0, 0, 0);

        assertThat(report.telemetryProblem).as("only the client side is missing").isNull();
        assertThat(report.outcomeProblem).contains("never opened");
        assertThat(report.pass).isFalse();
    }

    // ── review of the 15 September soak: a run that did not do its work must fail, loudly and early ──

    @Test
    void aWarmupWhoseRequestsWereRefusedFailsTheRunBeforeMeasuring() {
        // The soak's actual warmup: tens of thousands of requests, almost all 503 budget_recovering.
        assertThat(SoakScenario.warmupFailure(36_004, 78, true)).contains("warmup unsuccessful");
        assertThat(SoakScenario.warmupFailure(0, 0, true)).contains("no requests");
        assertThat(SoakScenario.warmupFailure(60_000, 60_000, false)).contains("did not drain");
        assertThat(SoakScenario.warmupFailure(60_000, 59_990, true)).isNull();
    }

    @Test
    void insufficientOrUnfinishedLoadFailsEvenWithBalancedAccounting() {
        assertThat(SoakScenario.loadFailure(2_880_000, 36_004, 36_004, 36_004)).contains("insufficient load");
        assertThat(SoakScenario.loadFailure(2_880_000, 2_870_000, 2_869_000, 2_869_000)).contains("started");
        assertThat(SoakScenario.loadFailure(2_880_000, 2_870_000, 2_870_000, 2_860_000)).contains("completed");
        assertThat(SoakScenario.loadFailure(2_880_000, 2_870_000, 2_870_000, 2_870_000)).isNull();

        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        completeRunEvidence();
        var baseline = new SoakScenario.LedgerSnapshot(0, BigDecimal.ZERO, 0);
        var end = new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500);
        var starved = new SoakScenario.Report(Instant.now().minusSeconds(WINDOW), 100,
                new SoakScenario.DrainResult(true, 10, end), baseline,
                0, 0, 0, 0, new SoakScenario.LoadCounts(2_880_000, 100, 100, 100));
        assertThat(starved.pass).as("100 balanced requests are not a four-hour soak").isFalse();
        assertThat(starved.loadProblem).as("this is the gate under test").contains("insufficient load");
        assertThat(starved.telemetryProblem).isNull();
        assertThat(starved.outcomeProblem).isNull();
    }
}
