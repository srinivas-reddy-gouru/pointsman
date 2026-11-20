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
        synchronized (SoakScenario.latencies) { SoakScenario.latencies.reset(); }
        SoakScenario.cohortLatencies.clear();
        synchronized (SoakScenario.promSeries) { SoakScenario.promSeries.clear(); }
    }

    static final long MIB = 1024L * 1024L;
    static final long CEILING = 512 * MIB;

    /** One retained resource sample in the series' own layout, looked up by column name like the gate does. */
    static String sample(String endpoint, long epochMs, long heap, long gcCount, long delivered, long uptime,
                         String heapMax, String reconcileErrors, String replayFailures, String settlementFailures) {
        String[] header = SoakScenario.PROM_HEADER.split(",", -1);
        String[] row = new String[header.length];
        java.util.Arrays.fill(row, "0");
        for (int i = 0; i < header.length; i++) {
            switch (header[i]) {
                case "epoch_ms" -> row[i] = Long.toString(epochMs);
                case "endpoint" -> row[i] = endpoint;
                case "heap_bytes" -> row[i] = Long.toString(heap);
                case "gc_pause_count" -> row[i] = Long.toString(gcCount);
                case "journal_delivered" -> row[i] = Long.toString(delivered);
                case "process_uptime_s" -> row[i] = Long.toString(uptime);
                case "heap_max_bytes" -> row[i] = heapMax;
                case "limits_reconcile_errors" -> row[i] = reconcileErrors;
                case "journal_replay_failures" -> row[i] = replayFailures;
                case "stream_settlement_failures" -> row[i] = settlementFailures;
                default -> { }
            }
        }
        return String.join(",", row);
    }

    /** A healthy series: both replicas sampled through the window, uptime rising, counters observed and flat. */
    static java.util.List<String> healthySeries(long windowStartMs) {
        java.util.List<String> s = new java.util.ArrayList<>();
        s.add(SoakScenario.PROM_HEADER);
        for (int i = 0; i < 4; i++) {
            long t = windowStartMs + i * 15_000L;
            s.add(sample(A, t, 200 * MIB, 100 + i, 1000 + i * 10, 600 + i * 15, Long.toString(CEILING), "0", "0", "0"));
            s.add(sample(B, t, 190 * MIB, 90 + i, 900 + i * 10, 600 + i * 15, Long.toString(CEILING), "0", "0", "0"));
        }
        return s;
    }

    /** Full scrape coverage on both replicas, a healthy resource series, measured latencies and a retained client
     *  side: the evidence a passing run must have. */
    private void completeRunEvidence() {
        SoakScenario.promScrapeAttempts.put(A, new AtomicLong(EXPECTED));
        SoakScenario.promScrapeAttempts.put(B, new AtomicLong(EXPECTED));
        synchronized (SoakScenario.promSeries) {
            SoakScenario.promSeries.clear();
            SoakScenario.promSeries.addAll(healthySeries(Instant.now().minusSeconds(WINDOW).toEpochMilli()));
        }
        synchronized (SoakScenario.latencies) {
            for (int i = 0; i < 100; i++) SoakScenario.latencies.recordValue(300_000);   // 300 ms
        }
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
        return report(successes, end, 100 * MIB, 100 * MIB, 110 * MIB, 110 * MIB);
    }

    private SoakScenario.Report report(long successes, SoakScenario.LedgerSnapshot end,
                                       long warmA, long warmB, long endA, long endB) {
        var baseline = new SoakScenario.LedgerSnapshot(0, BigDecimal.ZERO, 0);
        return new SoakScenario.Report(Instant.now().minusSeconds(WINDOW), successes,
                new SoakScenario.DrainResult(true, 10, end), baseline, warmA, warmB, endA, endB);
    }

    private static void assertOnlyThisGateFailed(SoakScenario.Report report, String gate) {
        assertThat(report.pass).isFalse();
        if (!gate.equals("latency")) assertThat(report.latencyProblem).as("latency stayed silent").isNull();
        if (!gate.equals("heap")) assertThat(report.heapProblem).as("heap stayed silent").isNull();
        if (!gate.equals("stability")) assertThat(report.stabilityProblem).as("stability stayed silent").isNull();
        assertThat(report.telemetryProblem).isNull();
        assertThat(report.outcomeProblem).isNull();
        assertThat(report.loadProblem).isNull();
        assertThat(report.successfulTraffic).isTrue();
    }

    // ── the performance and resource gates (17 September): the reproduced false pass, then one negative per gate ──

    @Test
    void theReproducedLatencyAndHeapFalsePassNowFails() {
        // An isolated report with p99 29 s and post-GC floors 100 -> 490 MiB on BOTH replicas passed before these gates.
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        completeRunEvidence();
        synchronized (SoakScenario.latencies) {
            SoakScenario.latencies.reset();
            for (int i = 0; i < 100; i++) SoakScenario.latencies.recordValue(29_000_000);   // 29 s
        }
        var end = new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500);
        SoakScenario.Report report = report(100, end, 100 * MIB, 100 * MIB, 490 * MIB, 490 * MIB);

        assertThat(report.pass).isFalse();
        assertThat(report.latencyProblem).as("HdrHistogram keeps 3 significant digits").matches("all p99 290\\d\\d ms above 5000 ms");
        assertThat(report.heapProblem).contains("A post-GC floor grew 390.0MB").contains("B post-GC floor grew 390.0MB")
                .contains("leaves 4% of the 512.0MB ceiling free");
        assertThat(report.stabilityProblem).isNull();
        assertThat(report.telemetryProblem).isNull();
        assertThat(report.outcomeProblem).isNull();
        assertThat(report.successfulTraffic).isTrue();
    }

    @Test
    void latencyAboveTheBoundFailsOnItsOwn() {
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        completeRunEvidence();
        synchronized (SoakScenario.latencies) {
            SoakScenario.latencies.reset();
            for (int i = 0; i < 100; i++) SoakScenario.latencies.recordValue(6_000_000);
        }
        var end = new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500);
        SoakScenario.Report report = report(100, end, 100 * MIB, 100 * MIB, 110 * MIB, 110 * MIB);
        assertOnlyThisGateFailed(report, "latency");
        assertThat(report.latencyProblem).matches("all p99 600\\d ms above 5000 ms");
    }

    @Test
    void slowReadersHaveTheirOwnBoundAndDoNotHideNormalCalls() {
        assertThat(SoakScenario.latencyFailure(java.util.Map.of("sync", 300L, "sse_slow", 8_000L)))
                .as("a paced reader at 8 s is within its own bound").isNull();
        assertThat(SoakScenario.latencyFailure(java.util.Map.of("sync", 8_000L, "sse_slow", 800L)))
                .as("a normal call at 8 s is not").contains("sync p99 8000 ms above 5000 ms").doesNotContain("sse_slow");
        assertThat(SoakScenario.latencyFailure(java.util.Map.of("sse_slow", 12_000L)))
                .contains("sse_slow p99 12000 ms above 10000 ms");
        assertThat(SoakScenario.latencyFailure(java.util.Map.of())).contains("no successful request latency");
    }

    @Test
    void heapGrowthAndHeadroomAreJudgedPerReplica() {
        var end = new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500);
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        completeRunEvidence();
        SoakScenario.Report grewOnB = report(100, end, 100 * MIB, 100 * MIB, 110 * MIB, 200 * MIB);
        assertOnlyThisGateFailed(grewOnB, "heap");
        assertThat(grewOnB.heapProblem).contains("B post-GC floor grew 100.0MB").doesNotContain("A post-GC");

        assertThat(SoakScenario.heapFailure("A", 100 * MIB, 120 * MIB, CEILING)).isNull();
        assertThat(SoakScenario.heapFailure("A", 380 * MIB, 400 * MIB, CEILING))
                .as("no growth, but 22% headroom").contains("leaves 22% of the 512.0MB ceiling free, below 25%");
        assertThat(SoakScenario.heapFailure("A", 100 * MIB, 120 * MIB, null))
                .as("an unobserved ceiling is not a healthy one").contains("ceiling was not observed");
    }

    @Test
    void aRestartOrCounterResetInsideTheWindowFails() {
        long t0 = Instant.now().minusSeconds(WINDOW).toEpochMilli();
        java.util.List<String> restarted = healthySeries(t0);
        restarted.add(sample(B, t0 + 60_000, 190 * MIB, 2, 5, 12, Long.toString(CEILING), "0", "0", "0"));   // uptime 12 s
        assertThat(SoakScenario.stabilityFailure(restarted, t0)).contains(B + ": the process restarted");

        java.util.List<String> reset = healthySeries(t0);
        reset.add(sample(A, t0 + 60_000, 200 * MIB, 3, 1030, 660, Long.toString(CEILING), "0", "0", "0"));   // GC count fell
        assertThat(SoakScenario.stabilityFailure(reset, t0)).contains(A + ": a counter reset");

        assertThat(SoakScenario.stabilityFailure(healthySeries(t0), t0)).isNull();
    }

    @Test
    void anAccountingFailureCounterMayNotRiseAndMustBeObserved() {
        long t0 = Instant.now().minusSeconds(WINDOW).toEpochMilli();
        java.util.List<String> rose = healthySeries(t0);
        rose.add(sample(B, t0 + 60_000, 190 * MIB, 94, 940, 660, Long.toString(CEILING), "0", "0", "1"));
        assertThat(SoakScenario.stabilityFailure(rose, t0))
                .contains(B + ": gateway_stream_settlement_failures_total rose by 1").doesNotContain(A + ":");

        java.util.List<String> unobserved = new java.util.ArrayList<>();
        unobserved.add(SoakScenario.PROM_HEADER);
        for (int i = 0; i < 4; i++) {
            unobserved.add(sample(A, t0 + i * 15_000L, 200 * MIB, 100 + i, 1000 + i, 600 + i, Long.toString(CEILING), "NA", "0", "0"));
            unobserved.add(sample(B, t0 + i * 15_000L, 190 * MIB, 90 + i, 900 + i, 600 + i, Long.toString(CEILING), "0", "0", "0"));
        }
        assertThat(SoakScenario.stabilityFailure(unobserved, t0))
                .as("a counter absent from every scrape is not a zero")
                .contains(A + ": pointsman_limits_engine_errors_total{stage=\"reconcile\"} never observed");

        // Through the report: only the stability gate speaks.
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        completeRunEvidence();
        synchronized (SoakScenario.promSeries) { SoakScenario.promSeries.clear(); SoakScenario.promSeries.addAll(rose); }
        var end = new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500);
        assertOnlyThisGateFailed(report(100, end, 100 * MIB, 100 * MIB, 110 * MIB, 110 * MIB), "stability");
    }

    /** The same sample with the named columns unread (NA), as a scrape that lacked them is retained. */
    static String withNA(String line, String... columns) {
        String[] header = SoakScenario.PROM_HEADER.split(",", -1);
        String[] row = line.split(",", -1);
        for (String c : columns) for (int i = 0; i < header.length; i++) if (header[i].equals(c)) row[i] = "NA";
        return String.join(",", row);
    }

    /** A series of {@code n} samples per replica in which the given column is NA on replica A for the given
     *  sample indexes; everything else healthy. */
    static java.util.List<String> seriesWithGaps(long t0, int n, String column, java.util.Set<Integer> gapsOnA) {
        java.util.List<String> s = new java.util.ArrayList<>();
        s.add(SoakScenario.PROM_HEADER);
        for (int i = 0; i < n; i++) {
            long t = t0 + i * 15_000L;
            String a = sample(A, t, 200 * MIB, 100 + i, 1000 + i * 10, 600 + i * 15, Long.toString(CEILING), "0", "0", "0");
            s.add(gapsOnA.contains(i) ? withNA(a, column) : a);
            s.add(sample(B, t, 190 * MIB, 90 + i, 900 + i * 10, 600 + i * 15, Long.toString(CEILING), "0", "0", "0"));
        }
        return s;
    }

    @Test
    void uptimeGcCountOrJournalDeliveriesUnreadThroughTheWindowFail() {
        // Before 18 September these three could be NA in every sample and the gate passed: a null reading was
        // skipped, so a replica that was never observed read as one that never restarted.
        long t0 = Instant.now().minusSeconds(WINDOW).toEpochMilli();
        for (String[] column : new String[][] {
                {"process_uptime_s", "uptime"}, {"gc_pause_count", "GC count"}, {"journal_delivered", "journal deliveries"}}) {
            java.util.List<String> s = seriesWithGaps(t0, 4, column[0], java.util.Set.of(0, 1, 2, 3));
            assertThat(SoakScenario.stabilityFailure(s, t0)).as(column[0] + " never read")
                    .contains(A + ": " + column[1] + " never observed in the window").doesNotContain(B + ":");
        }
        assertThat(SoakScenario.stabilityFailure(healthySeries(t0), t0)).as("the positive control").isNull();
    }

    @Test
    void sparseReadingsBelowTheObservationShareFail() {
        long t0 = Instant.now().minusSeconds(WINDOW).toEpochMilli();
        java.util.List<String> sparse = seriesWithGaps(t0, 10, "process_uptime_s", java.util.Set.of(1, 4, 7));   // 7 of 10
        assertThat(SoakScenario.stabilityFailure(sparse, t0))
                .contains(A + ": uptime observed in 7 of 10 samples, below 90%");
        java.util.List<String> oneGap = seriesWithGaps(t0, 10, "process_uptime_s", java.util.Set.of(4));       // 9 of 10
        assertThat(SoakScenario.stabilityFailure(oneGap, t0)).as("at the share, a single missed scrape is tolerated").isNull();
        java.util.List<String> counterSparse = seriesWithGaps(t0, 10, "limits_reconcile_errors", java.util.Set.of(3, 5, 6, 8));
        assertThat(SoakScenario.stabilityFailure(counterSparse, t0))
                .contains(A + ": pointsman_limits_engine_errors_total{stage=\"reconcile\"} observed in 6 of 10 samples");
    }

    @Test
    void aFailureCounterFirstSeenLateHasNoBaseline() {
        // NA for the first half of the window, then 0: the delta 0 -> 0 says nothing about the first half.
        long t0 = Instant.now().minusSeconds(WINDOW).toEpochMilli();
        java.util.List<String> late = seriesWithGaps(t0, 40, "journal_replay_failures", java.util.Set.of(0, 1, 2, 3));   // 36 of 40 = 90%
        assertThat(SoakScenario.stabilityFailure(late, t0))
                .contains(A + ": gateway_usage_journal_replay_failures_total has no baseline in the first 3 samples of the window (first observed at sample 5)");
        java.util.List<String> early = seriesWithGaps(t0, 40, "journal_replay_failures", java.util.Set.of(1, 2, 3, 4));   // sample 1 present
        assertThat(SoakScenario.stabilityFailure(early, t0)).as("a baseline at the window start is enough").isNull();
    }

    @Test
    void aFailureCounterThatFellInsideTheWindowIsAResetNotAQuietWindow() {
        long t0 = Instant.now().minusSeconds(WINDOW).toEpochMilli();
        java.util.List<String> s = new java.util.ArrayList<>();
        s.add(SoakScenario.PROM_HEADER);
        String[] settlement = {"5", "5", "0", "0"};   // a replica restarted with a fresh registry, or the counter was re-created
        for (int i = 0; i < 4; i++) {
            long t = t0 + i * 15_000L;
            s.add(sample(A, t, 200 * MIB, 100 + i, 1000 + i, 600 + i, Long.toString(CEILING), "0", "0", settlement[i]));
            s.add(sample(B, t, 190 * MIB, 90 + i, 900 + i, 600 + i, Long.toString(CEILING), "0", "0", "0"));
        }
        assertThat(SoakScenario.stabilityFailure(s, t0))
                .contains(A + ": a counter reset inside the window (gateway_stream_settlement_failures_total fell 5 -> 0)")
                .doesNotContain("rose by");
    }

    @Test
    void samplesBeforeTheMeasuredWindowDoNotCountAgainstIt() {
        // Warmup activates budgets and may legitimately count failures; the window starts at soakStart.
        long t0 = Instant.now().minusSeconds(WINDOW).toEpochMilli();
        java.util.List<String> s = healthySeries(t0);
        s.add(1, sample(A, t0 - 60_000, 200 * MIB, 50, 500, 500, Long.toString(CEILING), "0", "5", "0"));   // before the window
        assertThat(SoakScenario.stabilityFailure(s, t0)).isNull();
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
    @Test
    void failedGcAttachCannotProduceAQualifiedHeapFloor() throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "exit 7").start();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SoakScenario.requireCompletedGc(
                process, "fixture", java.time.Duration.ofSeconds(2)))
                .isInstanceOf(IOException.class).hasMessageContaining("exit 7");
    }

    @Test
    void successfulGcAttachIsAccepted() throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "exit 0").start();
        SoakScenario.requireCompletedGc(process, "fixture", java.time.Duration.ofSeconds(2));
        assertThat(process.exitValue()).isZero();
    }

    @Test
    void timedOutGcIsStoppedAndCannotProduceAQualifiedHeapFloor() throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> SoakScenario.requireCompletedGc(
                    process, "fixture", java.time.Duration.ofMillis(50)))
                    .isInstanceOf(IOException.class).hasMessageContaining("timed out");
            assertThat(process.isAlive()).isFalse();
        } finally {
            process.destroyForcibly();
            process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }
}
