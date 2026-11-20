package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.sync.RedisCommands;
import org.HdrHistogram.Histogram;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scenario 1 — steady-state soak. Open-loop fixed-arrival-rate load through the FULL path
 * (auth → guardrails → cache(miss+store) → admit → provider → reconcile → usage-write), two gateway
 * instances round-robin, HdrHistogram latencies, prometheus polling for heap/GC/Hikari.
 *
 * <p>Verdicts, per the review's tightenings:
 * <ul>
 *   <li><b>Heap keys off the post-GC floor</b>: jcmd GC.run at warmup end and at soak end; the
 *       settled floors are compared (a rising trough = leak; rising sawtooth alone = churn). The
 *       raw slope is recorded too, but the floor is the verdict.</li>
 *   <li><b>Counter exactness drains first</b>: the usage write is async and reconcile is
 *       post-response, so the harness stops load, then polls usage_events until the count is stable
 *       for {@code DRAIN_STABLE_SECONDS}, then asserts exact equality — with a loud timeout,
 *       because non-convergence would be a real dropped-write bug.</li>
 * </ul>
 *
 * HTTP-only: no test hooks in gateway code. Config via env (defaults in parens).
 */
public final class SoakScenario {

    // ── knobs ──
    static final String GATEWAY_A = env("GATEWAY_A", "http://localhost:8080");
    static final String GATEWAY_B = env("GATEWAY_B", "http://localhost:8081");
    static final int    RPS         = Integer.parseInt(env("RPS", "100"));
    static final int    WARMUP_MIN  = Integer.parseInt(env("WARMUP_MIN", "2"));
    static volatile WorkloadTiming measuredTiming;
    static final int CLIENT_DRAIN_SECONDS = Integer.parseInt(env("SOAK_CLIENT_DRAIN_SECONDS", "60"));
    static final int TICKER_STOP_SECONDS = Integer.parseInt(env("SOAK_TICKER_STOP_SECONDS", "5"));
    static final int    SOAK_MIN    = Integer.parseInt(env("SOAK_MIN", "13"));
    static final int    REPEAT_PCT  = Integer.parseInt(env("REPEAT_PCT", "0"));   // 0 → exactness stays exact
    /** Unset = the original single-cohort soak, gates unchanged. Set = the mixed workload (see MixedWorkload). */
    static final MixedWorkload.Mix MIX = env("SOAK_MIX", "").isBlank() ? null : MixedWorkload.parse(env("SOAK_MIX", ""));
    /** The slow reader's pause before each SSE line, and when the sync-cancel cohort aborts. */
    static final long   SLOW_PAUSE_MS = Long.parseLong(env("SOAK_SLOW_PAUSE_MS", "100"));
    static final long   SYNC_ABORT_MS = Long.parseLong(env("SOAK_SYNC_ABORT_MS", "100"));
    /** Measured-phase requests and exercised observations per cohort: {requests, exercised}. */
    static final Map<MixedWorkload.Cohort, AtomicLong[]> cohortCounts = new ConcurrentHashMap<>();
    /** Measured-phase responses outside 2xx from cohorts that are NOT meant to be cut short. */
    static final AtomicLong nonCancelFailures = new AtomicLong();

    // ── THE QUALIFICATION PROFILE'S PERFORMANCE AND RESOURCE CRITERIA. Until 17 September the verdict never looked at
    //    latency or heap: an isolated report with p99 29 s and floors 100 -> 490 MiB on both replicas passed. Every
    //    bound is a knob (defaults are the profile), logged at start and copied into the run's PROFILE.txt by the driver,
    //    and never changed after a run to make it pass. ──
    /** p99 of successful requests in the measured window, per cohort, for cohorts the client reads promptly. */
    static final long   P99_MAX_MS = Long.parseLong(env("SOAK_P99_MAX_MS", "5000"));
    /** The slow-reader cohort paces its own reads (SOAK_SLOW_PAUSE_MS per line), so its latency is judged on its own
     *  bound: it may neither hide behind the fast cohorts nor be blamed on the gateway. */
    static final long   SLOW_READER_P99_MAX_MS = Long.parseLong(env("SOAK_SLOW_READER_P99_MAX_MS", "10000"));
    /** Growth of the post-GC heap floor from the end of warmup to the end of the soak, per replica. */
    static final long   HEAP_FLOOR_GROWTH_MAX_MB = Long.parseLong(env("SOAK_HEAP_FLOOR_GROWTH_MAX_MB", "64"));
    /** The end floor must leave at least this share of the heap ceiling (jvm_memory_max_bytes) free, per replica. */
    static final double HEAP_HEADROOM_MIN_PERCENT = Double.parseDouble(env("SOAK_HEAP_HEADROOM_MIN_PERCENT", "25"));
    /** A clean soak injects no faults, so no accounting-failure counter may rise on either replica in the window. */
    static final long   MAX_UNEXPECTED_FAILURES = Long.parseLong(env("SOAK_MAX_UNEXPECTED_FAILURES", "0"));
    /** Share of a replica's usable samples in the window that must carry EACH stability reading - uptime, GC count,
     *  journal deliveries, every accounting-failure counter. A reading that is missing is not a healthy one, and a
     *  replica whose uptime was never read cannot be said not to have restarted. Below this share the gate fails. */
    static final double STABILITY_MIN_OBSERVATION_PERCENT = Double.parseDouble(env("SOAK_STABILITY_MIN_OBSERVATION_PERCENT", "90"));
    /** A failure counter's first reading must fall within this many samples of the window start: its verdict is a
     *  delta against that baseline, and a baseline taken late is blind to what rose before it. */
    static final int    STABILITY_BASELINE_WITHIN_SAMPLES = Integer.parseInt(env("SOAK_STABILITY_BASELINE_WITHIN_SAMPLES", "3"));
    /** Per-cohort latency histograms for the mixed workload (successful, not deliberately cut short). */
    static final Map<MixedWorkload.Cohort, Histogram> cohortLatencies = new ConcurrentHashMap<>();

    static String thresholdsSummary() {
        return ("p99_max_ms=%d slow_reader_p99_max_ms=%d heap_floor_growth_max_mb=%d heap_headroom_min_percent=%.0f "
                + "max_unexpected_failures=%d telemetry_min_coverage_percent=%.0f telemetry_max_missing_percent=%.1f "
                + "stability_min_observation_percent=%.0f stability_baseline_within_samples=%d")
                .formatted(P99_MAX_MS, SLOW_READER_P99_MAX_MS, HEAP_FLOOR_GROWTH_MAX_MB, HEAP_HEADROOM_MIN_PERCENT,
                        MAX_UNEXPECTED_FAILURES, MIN_SAMPLE_COVERAGE_PERCENT, MAX_MISSING_PERCENT,
                        STABILITY_MIN_OBSERVATION_PERCENT, STABILITY_BASELINE_WITHIN_SAMPLES);
    }
    static final int    COUNTER_SCAN_COUNT = Integer.parseInt(env("COUNTER_SCAN_COUNT", "500"));
    static final String PG_URL      = env("PG_URL", "jdbc:postgresql://localhost:5434/pointsman"
            + "?connectTimeout=10&socketTimeout=30&loginTimeout=10");   // a strangled PG must not hang main
    static final String PG_USER     = env("PG_USER", "postgres");
    static final String PG_PASSWORD = env("PG_PASSWORD", "postgres");
    static final String REDIS_URI   = env("REDIS_URI", "redis://localhost:6380");
    static final String ADMIN_USER  = env("ADMIN_USER", "loadadmin");
    static final String ADMIN_PASS  = env("ADMIN_PASS", "loadpass123");
    static final Path   PIDS_FILE   = Path.of(env("PIDS_FILE", ".gateway-pids"));
    static final Path   BASELINE_MD = Path.of(env("BASELINE_MD", "../docs/project/record/perf-baseline.md"));
    static final int    DRAIN_STABLE_SECONDS  = 10;
    static final int    DRAIN_TIMEOUT_SECONDS = 120;
    /** The warmup must actually work: at least this fraction of completed warmup requests 2xx (and some completed). */
    static final double WARMUP_MIN_SUCCESS   = Double.parseDouble(env("WARMUP_MIN_SUCCESS", "0.99"));
    /** The measured phase must schedule at least this fraction of RPS x SOAK_MIN x 60 (ticker drift allowance). */
    static final double MIN_LOAD_RATIO       = Double.parseDouble(env("MIN_LOAD_RATIO", "0.98"));
    /** No request completing for this long while load is scheduled is a stall: fail fast, never hang. */
    static final int    PROGRESS_STALL_SECONDS = Integer.parseInt(env("PROGRESS_STALL_SECONDS", "90"));
    /** Beyond warmup + soak + this margin the process halts, whatever it is waiting on. */
    static final int    DEADLINE_MARGIN_MIN  = Integer.parseInt(env("DEADLINE_MARGIN_MIN", "20"));

    // Provider stub arithmetic (wiremock/mappings/chat-completions.json): 25 in / 50 out per call.
    static final BigDecimal COST_PER_CALL = new BigDecimal("0.0002").multiply(BigDecimal.valueOf(25))
            .add(new BigDecimal("0.0006").multiply(BigDecimal.valueOf(50)))
            .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);   // = 0.000035 USD

    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    // ── run state ──
    static volatile String apiKey;
    static volatile java.util.UUID apiKeyId;
    static volatile java.util.UUID budgetRuleId;
    static volatile java.time.YearMonth budgetMonth;
    static final Histogram latencies = new Histogram(TimeUnit.MINUTES.toMicros(2), 3);
    static final Map<Integer, AtomicLong> statusCounts = new ConcurrentHashMap<>();
    static final Map<String, AtomicLong> cacheHeaderCounts = new ConcurrentHashMap<>();
    static final AtomicLong inFlight = new AtomicLong();
    static final List<String> promSeries = new ArrayList<>();   // csv rows, synchronized adds

    // ── the five counts a report must keep apart (a ledger count is not what the generator attempted) ──
    /** Warmup: requests started, completed (answered or failed), and answered 2xx. */
    static final AtomicLong warmupStarted = new AtomicLong();
    static final AtomicLong warmupCompleted = new AtomicLong();
    static final AtomicLong warmupSuccessful = new AtomicLong();
    /** Warmup outcomes by HTTP status (-1 = the request threw), kept apart from the measured phase's statusCounts. */
    static final Map<Integer, AtomicLong> warmupStatusCounts = new ConcurrentHashMap<>();
    /** The first few distinct failure descriptions (exception class and message, or status and body head), both phases:
     *  a failed run must say what failed, not only how many (smoke of 15 September: 17,777 unexplained failures). */
    static final Map<String, AtomicLong> failureSamples = new ConcurrentHashMap<>();
    static final int FAILURE_SAMPLE_LIMIT = 10;
    /** Measured soak: ticks scheduled, requests started, requests completed. Successful = statusCounts 2xx. */
    static final AtomicLong scheduled = new AtomicLong();
    static final AtomicLong started = new AtomicLong();
    static final AtomicLong completed = new AtomicLong();
    /** Why the run was stopped early, when a watchdog stopped it. */
    static final java.util.concurrent.atomic.AtomicReference<String> stopReason =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Never hangs, never hides the cause (review of the 15 September soak: an exception ended main, a non-daemon
     * executor kept the JVM alive, and Maven waited forever in joinNonDaemonThreads). Every executor is daemon and
     * closed in {@code finally}; the original exception is logged with its stack; the process always exits, with 0
     * only for a PASS; a deadline halts it outright.
     */
    public static void main(String[] args) {
        List<ExecutorService> executors = new java.util.concurrent.CopyOnWriteArrayList<>();
        startDeadline();
        int code;
        try {
            code = run(executors) ? 0 : 1;
        } catch (Throwable t) {
            log("SOAK ABORTED: " + (stopReason.get() != null ? stopReason.get() + " - " : "") + t);
            t.printStackTrace(System.out);
            code = 2;
        } finally {
            for (ExecutorService executor : executors) {
                executor.shutdownNow();
            }
        }
        log("exit code " + code);
        System.out.flush();
        System.exit(code);
    }

    static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** The overall deadline: a daemon thread that halts the JVM if the run outlives warmup + soak + margin. */
    static void startDeadline() {
        long deadlineMillis = Duration.ofMinutes(WARMUP_MIN + SOAK_MIN + DEADLINE_MARGIN_MIN).toMillis();
        Thread deadline = new Thread(() -> {
            try {
                Thread.sleep(deadlineMillis);
                log("DEADLINE EXCEEDED after %d min: halting (exit 3)".formatted(deadlineMillis / 60_000));
                System.out.flush();
                Runtime.getRuntime().halt(3);
            } catch (InterruptedException ignored) {
                // the run finished first
            }
        }, "soak-deadline");
        deadline.setDaemon(true);
        deadline.start();
    }

    /** True only while a ticker is scheduling requests. Quiescing and draining are bounded by their own timeouts and by
     *  the deadline; the 15 September journal smoke was aborted by this watchdog while the ledger was still draining. */
    static final java.util.concurrent.atomic.AtomicBoolean loadScheduled = new java.util.concurrent.atomic.AtomicBoolean();

    /** 2xx responses in the measured phase so far. */
    static long soakSuccessful() {
        return statusCounts.entrySet().stream()
                .filter(e -> e.getKey() >= 200 && e.getKey() < 300)
                .mapToLong(e -> e.getValue().get())
                .sum();
    }

    /** The stall decision: no success for longer than the limit while load is scheduled. */
    static boolean stalled(boolean scheduling, long millisSinceLastCompletion, int stallSeconds) {
        return scheduling && millisSinceLastCompletion > stallSeconds * 1000L;
    }

    /** The progress watchdog: while load is scheduled, some request must complete every PROGRESS_STALL_SECONDS. */
    static void watchProgress(ScheduledExecutorService watchdog, Thread main) {
        AtomicLong last = new AtomicLong(-1);
        AtomicLong lastChange = new AtomicLong(System.currentTimeMillis());
        watchdog.scheduleAtFixedRate(() -> {
            // Successes, not completions: the 15 September four-hour soak kept "completing" 503s and timeouts for 70
            // minutes after both gateways had stalled, and a watchdog counting completions saw progress.
            long done = warmupSuccessful.get() + soakSuccessful();
            long now = System.currentTimeMillis();
            boolean scheduling = loadScheduled.get();
            if (done != last.getAndSet(done) || !scheduling) {
                lastChange.set(now);   // outside scheduled load the clock restarts, so a new phase gets a full window
            } else if (stalled(scheduling, now - lastChange.get(), PROGRESS_STALL_SECONDS) && stopReason.get() == null) {
                stopReason.set("NO PROGRESS: no request succeeded for %ds (successful=%d)"
                        .formatted(PROGRESS_STALL_SECONDS, done));
                log(stopReason.get());
                main.interrupt();
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    /** The warmup gate: a run whose warmup did not work measures nothing, so it stops there. Null = passes. */
    static String warmupFailure(long completedRequests, long successfulRequests, boolean drained) {
        if (completedRequests == 0) {
            return "warmup completed no requests";
        }
        if (successfulRequests < Math.ceil(completedRequests * WARMUP_MIN_SUCCESS)) {
            return "warmup unsuccessful: %d of %d completed requests were 2xx (need %.0f%%)"
                    .formatted(successfulRequests, completedRequests, WARMUP_MIN_SUCCESS * 100);
        }
        if (!drained) {
            return "warmup ledger did not drain";
        }
        return null;
    }

    /** The achieved-load gate over the measured phase. Null = passes. */
    static String loadFailure(long expectedScheduled, long scheduledTicks, long startedRequests, long completedRequests) {
        if (scheduledTicks < Math.floor(expectedScheduled * MIN_LOAD_RATIO)) {
            return "insufficient load: %d scheduled of %d expected".formatted(scheduledTicks, expectedScheduled);
        }
        if (startedRequests != scheduledTicks) {
            return "scheduled %d but started %d".formatted(scheduledTicks, startedRequests);
        }
        if (completedRequests != startedRequests) {
            return "started %d but completed %d".formatted(startedRequests, completedRequests);
        }
        return null;
    }

    static boolean run(List<ExecutorService> executors) throws Exception {
        log("soak thresholds: " + thresholdsSummary());
        log("soak config: RPS=%d warmup=%dmin soak=%dmin repeat=%d%% stall=%ds deadline+%dmin mix=%s"
                .formatted(RPS, WARMUP_MIN, SOAK_MIN, REPEAT_PCT, PROGRESS_STALL_SECONDS, DEADLINE_MARGIN_MIN,
                        MIX == null ? "(single cohort)" : MIX + " slow_pause=" + SLOW_PAUSE_MS + "ms sync_abort="
                                + SYNC_ABORT_MS + "ms"));
        waitForHealth(GATEWAY_A); waitForHealth(GATEWAY_B);
        setUpIdentityAndRegistry();

        ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(daemon("soak-poller"));
        executors.add(poller);
        poller.scheduleAtFixedRate(SoakScenario::pollPrometheus, 0, 15, TimeUnit.SECONDS);
        ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(daemon("soak-progress"));
        executors.add(watchdog);
        watchProgress(watchdog, Thread.currentThread());
        ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor();
        executors.add(vthreads);
        AtomicLong sent = new AtomicLong();
        long periodNanos = 1_000_000_000L / RPS;

        // ── warmup phase (its own ticker; everything it produces is later subtracted as a baseline) ──
        // The client outcomes open BEFORE warmup. The ledger the reconciliation reads is scoped to the run, warmup
        // included, and outcomes opened only for the measured phase left every warmup row without its client
        // request (mixed smoke of 16 September: 23,747 unexplained rows). Rows carry their phase, so nothing is mixed.
        OutcomeLog.open();
        log("warmup %d min…".formatted(WARMUP_MIN));
        ScheduledExecutorService warmupTicker = Executors.newSingleThreadScheduledExecutor(daemon("soak-warmup"));
        executors.add(warmupTicker);
        loadScheduled.set(true);
        warmupTicker.scheduleAtFixedRate(() -> vthreads.submit(() -> fire(sent.incrementAndGet(), false)),
                0, periodNanos, TimeUnit.NANOSECONDS);
        Thread.sleep(Duration.ofMinutes(WARMUP_MIN));
        warmupTicker.shutdownNow();
        loadScheduled.set(false);
        quiesceInFlight();
        boolean warmupDrained = drainUntilStable();             // settle async writers before baselining
        String warmupProblem = warmupFailure(warmupCompleted.get(), warmupSuccessful.get(), warmupDrained);
        log("warmup: started=%d completed=%d successful=%d drained=%s statuses=%s"
                .formatted(warmupStarted.get(), warmupCompleted.get(), warmupSuccessful.get(), warmupDrained,
                        warmupStatusCounts));
        if (!failureSamples.isEmpty()) {
            log("warmup failures: " + failureSummary());
        }
        if (warmupProblem != null) {
            log("VERDICT: FAIL (" + warmupProblem + "; statuses=" + warmupStatusCounts + ")");
            return false;
        }
        long warmupFloorA = settledPostGcHeap(GATEWAY_A);       // tightening #1: the trough, forced,
        long warmupFloorB = settledPostGcHeap(GATEWAY_B);       // sampled with zero load in flight
        LedgerSnapshot baseline = ledgerSnapshot();
        log("post-GC floor after warmup: A=%s B=%s; ledger baseline rows=%d".formatted(
                mb(warmupFloorA), mb(warmupFloorB), baseline.rows()));

        // ── measured soak (fresh ticker; exactness asserts DELTAS against the baseline) ──
        synchronized (latencies) { latencies.reset(); }
        statusCounts.clear(); cacheHeaderCounts.clear(); cohortCounts.clear(); nonCancelFailures.set(0);
        cohortLatencies.clear();
        measuredTiming = new WorkloadTiming(Path.of(env("EVIDENCE", "out"), "workload-timing.json"),
                RUN_ID, Duration.ofMinutes(SOAK_MIN).toMillis(), env("SOAK_OBSERVATION_POLICY_SHA256", ""));
        Instant soakStart = Instant.ofEpochMilli(measuredTiming.startWallMs());
        if (MIX != null && MIX.share(MixedWorkload.Cohort.GRP_BAL) > 0) {
            // adaptive packet: ratings are selected inside this window, before its cutoff (record contract v2)
            RatingSidecar.SOAK.start(Path.of(env("EVIDENCE", "out")), measuredTiming.startWallMs(),
                    Duration.ofMinutes(SOAK_MIN).toMillis());
        }
        log("soak %d min…".formatted(SOAK_MIN));
        ScheduledExecutorService soakTicker = Executors.newSingleThreadScheduledExecutor(daemon("soak-ticker"));
        executors.add(soakTicker);
        // Every request FIRED by the soak ticker is recorded — including ones that complete after the
        // window closes (we quiesce before reading counts). Client tally and ledger delta then count
        // the same population; a wall-clock recording flag leaks the in-flight tail.
        loadScheduled.set(true);
        soakTicker.scheduleAtFixedRate(() -> {
                    WorkloadTiming.Tick tick = measuredTiming.tick();
                    if (tick == null) return;
                    scheduled.incrementAndGet();
                    vthreads.submit(() -> fire(sent.incrementAndGet(), true, tick));
                }, 0, periodNanos, TimeUnit.NANOSECONDS);
        Thread.sleep(Duration.ofMinutes(SOAK_MIN));
        soakTicker.shutdownNow();
        if (!soakTicker.awaitTermination(TICKER_STOP_SECONDS, TimeUnit.SECONDS))
            throw new IllegalStateException("Measured ticker did not stop");
        measuredTiming.tickerStopped(scheduled.get());
        loadScheduled.set(false);
        quiesceMeasuredClients();
        if (MIX != null && MIX.share(MixedWorkload.Cohort.GRP_BAL) > 0) {
            RatingSidecar.SOAK.finish(Path.of(env("EVIDENCE", "out")));   // rating-ops.jsonl + ratings.json: every operation's fate
        }
        measuredTiming.clientsDrained(started.get(), completed.get(), inFlight.get());
        watchdog.shutdownNow();
        poller.shutdownNow();

        // ── tightening #2: drain the async writers, THEN assert (deltas vs the warmup baseline) ──
        long total2xx = statusCounts.entrySet().stream()
                .filter(e -> e.getKey() >= 200 && e.getKey() < 300)
                .mapToLong(e -> e.getValue().get()).sum();
        DrainResult drain = drainUsageEvents();

        long endFloorA = settledPostGcHeap(GATEWAY_A);
        long endFloorB = settledPostGcHeap(GATEWAY_B);

        OutcomeLog.close();   // flush and close BEFORE the report reads problem(), so a close failure is counted
        boolean timingComplete = measuredTiming.finish(drain.converged(), OutcomeLog.problem(),
                Path.of(env("EVIDENCE", "out"), "client-outcomes.csv"));
        Report r = new Report(soakStart, total2xx, drain, baseline, warmupFloorA, warmupFloorB, endFloorA, endFloorB,
                new LoadCounts((long) RPS * SOAK_MIN * 60, scheduled.get(), started.get(), completed.get()));
        r.print();
        // The baseline table records single-cohort counter exactness; a mixed run has no such number to put in it.
        if (MIX == null) r.appendBaselineMd();
        Files.write(Path.of("out/prom-series.csv"), promSeries, StandardCharsets.UTF_8);
        return r.pass && timingComplete;
    }

    /** What the generator attempted in the measured phase, kept apart from what succeeded and what the ledger holds. */
    record LoadCounts(long expectedScheduled, long scheduled, long started, long completed) {
        /** Counts that satisfy the load gate trivially, for reports built without a generator (the gate tests). */
        static LoadCounts observed(long requests) {
            long expected = (long) Math.ceil(requests / MIN_LOAD_RATIO);
            return new LoadCounts(Math.max(expected, requests), requests, requests, requests);
        }
    }

    // ── load ──
    static void fire(long n, boolean record) { fire(n, record, null); }

    static void fire(long n, boolean record, WorkloadTiming.Tick tick) {
        if (MIX != null) {
            fireMixed(n, record, tick);
            return;
        }
        boolean repeat = REPEAT_PCT > 0 && (n % 100) < REPEAT_PCT;
        // Disjoint-by-construction corpus: under the HASHING embedder, templated prompts that differ
        // only by a counter are lexically near-identical -> L2 semantic hits on almost every request
        // (the smoke run proved it: p50 10ms, refunded zero-cost rows). Random-word prompts keep
        // pairwise cosine far below the 0.92 threshold, so the measured path is the full one.
        String content = repeat ? repeatPrompt(n % 50) : randomPrompt(n);
        String body;
        try {
            body = JSON.writeValueAsString(Map.of(
                    "model", "gpt-load",
                    "temperature", 0.0,
                    "messages", List.of(Map.of("role", "user", "content", content))));
        } catch (IOException impossible) { throw new RuntimeException(impossible); }
        String replica = (n % 2 == 0) ? "A" : "B";
        String target = ("A".equals(replica) ? GATEWAY_A : GATEWAY_B) + "/v1/chat/completions";
        // The cohort rides in the id, so "which requests were cache repeats" is answerable from the retained
        // evidence rather than from a count that has to be taken on trust.
        String cohort = repeat ? "rep" : "new";
        String clientRequestId = clientRequestId(cohort, replica, n);
        HttpRequest req = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Request-ID", clientRequestId)
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        inFlight.incrementAndGet();
        (record ? started : warmupStarted).incrementAndGet();
        long start = System.nanoTime();
        long startedAt = System.currentTimeMillis();
        int status = -1;
        String code = "(none)";
        String echoed = "";
        String xCache = "(absent)";
        String gatewayId = "";
        try {
            HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            long micros = (System.nanoTime() - start) / 1_000;
            status = res.statusCode();
            gatewayId = gatewayRequestId(res.headers());
            echoed = res.headers().firstValue("X-Request-ID").orElse("");
            xCache = res.headers().firstValue("X-Cache").orElse("(absent)");
            if (record) {
                synchronized (latencies) { latencies.recordValue(Math.min(micros, latencies.getHighestTrackableValue())); }
                statusCounts.computeIfAbsent(res.statusCode(), k -> new AtomicLong()).incrementAndGet();
                cacheHeaderCounts.computeIfAbsent(xCache, k -> new AtomicLong()).incrementAndGet();
            } else {
                warmupStatusCounts.computeIfAbsent(res.statusCode(), k -> new AtomicLong()).incrementAndGet();
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    warmupSuccessful.incrementAndGet();
                }
            }
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                String responseBody = res.body() == null ? "" : res.body().replaceAll("\\s+", " ");
                code = FaultScenario.errorCode(res.body());
                sampleFailure("HTTP " + res.statusCode() + ": "
                        + responseBody.substring(0, Math.min(160, responseBody.length())));
            }
        } catch (Exception e) {
            if (record) statusCounts.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
            else warmupStatusCounts.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            code = e.getClass().getSimpleName();
            sampleFailure(e.getClass().getSimpleName() + (root != e ? " <- " + root.getClass().getSimpleName() : "")
                    + ": " + String.valueOf(root.getMessage()));
        } finally {
            // Written per request, including the ones that never got a status: a transport failure is an outcome
            // with accounting consequences, and a row that is simply absent cannot say so. status -1 means the
            // client never received one - NOT that the gateway never received the request.
            OutcomeLog.record("%s,%s,%s,%s,%d,%d,%d,%s,%s,%s,0,no,no,%d".formatted(
                    clientRequestId, cohort, record ? "MEASURED" : "WARMUP", replica, startedAt,
                    (System.nanoTime() - start) / 1_000_000, status, code.replace(',', ';'),
                    echoed.equals(clientRequestId) ? "yes" : "no", xCache.replace(',', ';'), content.length()) + (record ? measuredTiming.columns(tick, start) : ",-1,-1,-1")
                    + "," + gatewayId);
            (record ? completed : warmupCompleted).incrementAndGet();
            inFlight.decrementAndGet();
        }
    }

    /**
     * One request of the mixed workload. The cohort decides the body, how the response is read and whether the client
     * cuts it short; the outcome row records what was OBSERVED (chunks, terminator, disconnect, abort) so the cohort
     * gate and the reconciliation judge behaviour that happened rather than behaviour that was configured.
     */
    static void fireMixed(long n, boolean record, WorkloadTiming.Tick tick) {
        MixedWorkload.Cohort cohort = MixedWorkload.pick(MIX, n);
        String body = MixedWorkload.body(cohort, n);
        int promptChars = MixedWorkload.prompt(cohort, n).length();
        String replica = (n % 2 == 0) ? "A" : "B";
        String target = ("A".equals(replica) ? GATEWAY_A : GATEWAY_B) + "/v1/chat/completions";
        String clientRequestId = clientRequestId(cohort.code, replica, n);
        HttpRequest req = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Request-ID", clientRequestId)
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        inFlight.incrementAndGet();
        (record ? started : warmupStarted).incrementAndGet();
        long start = System.nanoTime();
        long startedAt = System.currentTimeMillis();
        int status = -1;
        String code = "(none)";
        String echoed = "";
        String xCache = "(absent)";
        String gatewayId = "";
        MixedWorkload.StreamRead stream = MixedWorkload.StreamRead.NONE;
        boolean aborted = false;
        try {
            if (cohort == MixedWorkload.Cohort.SYNC_CANCEL) {
                var future = HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofString());
                try {
                    HttpResponse<String> res = future.get(SYNC_ABORT_MS, TimeUnit.MILLISECONDS);
                    status = res.statusCode();
                    gatewayId = gatewayRequestId(res.headers());
                    echoed = res.headers().firstValue("X-Request-ID").orElse("");
                    xCache = res.headers().firstValue("X-Cache").orElse("(absent)");
                    if (status < 200 || status >= 300) code = FaultScenario.errorCode(res.body());
                } catch (java.util.concurrent.TimeoutException expected) {
                    future.cancel(true);   // the client leaves before the provider could have answered
                    aborted = true;
                    code = "client_abort";
                }
            } else if (cohort.streaming()) {
                HttpResponse<java.io.InputStream> res = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
                status = res.statusCode();
                gatewayId = gatewayRequestId(res.headers());
                echoed = res.headers().firstValue("X-Request-ID").orElse("");
                xCache = res.headers().firstValue("X-Cache").orElse("(absent)");
                if (status == 200) {
                    stream = MixedWorkload.readStream(res.body(), cohort, SLOW_PAUSE_MS);
                } else {
                    String errorBody;
                    try (var in = res.body()) { errorBody = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                    code = FaultScenario.errorCode(errorBody);
                    sampleFailure("HTTP " + status + " (" + cohort.code + "): " + errorBody.replaceAll("\\s+", " ")
                            .substring(0, Math.min(160, errorBody.length())));
                }
            } else {
                HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                status = res.statusCode();
                gatewayId = gatewayRequestId(res.headers());
                echoed = res.headers().firstValue("X-Request-ID").orElse("");
                xCache = res.headers().firstValue("X-Cache").orElse("(absent)");
                if (record && status == 200 && cohort == MixedWorkload.Cohort.GRP_BAL) {
                    // adaptive packet: sparse, late, revised and withdrawn ratings of measured balanced answers
                    RatingSidecar.SOAK.maybeSchedule(n, res.headers().firstValue("X-Decision-Receipt").orElse(null),
                            res.headers().firstValue("X-Decision-Id").orElse(null));
                }
                if (status < 200 || status >= 300) {
                    code = FaultScenario.errorCode(res.body());
                    String responseBody = res.body() == null ? "" : res.body().replaceAll("\\s+", " ");
                    sampleFailure("HTTP " + status + " (" + cohort.code + "): "
                            + responseBody.substring(0, Math.min(160, responseBody.length())));
                }
            }
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            code = e.getClass().getSimpleName();
            sampleFailure(cohort.code + " " + e.getClass().getSimpleName()
                    + (root != e ? " <- " + root.getClass().getSimpleName() : "") + ": " + root.getMessage());
        } finally {
            long micros = (System.nanoTime() - start) / 1_000;
            boolean exercised = MixedWorkload.exercised(cohort, status, xCache, stream, aborted);
            boolean cutShort = cohort == MixedWorkload.Cohort.SYNC_CANCEL;
            if (record) {
                statusCounts.computeIfAbsent(status, k -> new AtomicLong()).incrementAndGet();
                cacheHeaderCounts.computeIfAbsent(xCache, k -> new AtomicLong()).incrementAndGet();
                AtomicLong[] counts = cohortCounts.computeIfAbsent(cohort,
                        k -> new AtomicLong[] {new AtomicLong(), new AtomicLong()});
                counts[0].incrementAndGet();
                if (exercised) counts[1].incrementAndGet();
                if (!cutShort && (status < 200 || status >= 300)) nonCancelFailures.incrementAndGet();
                if (status >= 200 && status < 300 && !cutShort) {
                    synchronized (latencies) { latencies.recordValue(Math.min(micros, latencies.getHighestTrackableValue())); }
                    Histogram own = cohortLatencies.computeIfAbsent(cohort,
                            k -> new Histogram(TimeUnit.MINUTES.toMicros(2), 3));
                    synchronized (own) { own.recordValue(Math.min(micros, own.getHighestTrackableValue())); }
                }
            } else {
                warmupStatusCounts.computeIfAbsent(status, k -> new AtomicLong()).incrementAndGet();
                if ((status >= 200 && status < 300) || (cutShort && aborted)) warmupSuccessful.incrementAndGet();
            }
            OutcomeLog.record("%s,%s,%s,%s,%d,%d,%d,%s,%s,%s,%d,%s,%s,%d".formatted(
                    clientRequestId, cohort.code, record ? "MEASURED" : "WARMUP", replica, startedAt, micros / 1_000,
                    status, code.replace(',', ';'), echoed.equals(clientRequestId) ? "yes" : "no",
                    xCache.replace(',', ';'), stream.chunks(), stream.done() ? "yes" : "no",
                    stream.cancelled() || aborted ? "yes" : "no", promptChars)
                    + (record ? measuredTiming.columns(tick, start) : ",-1,-1,-1") + "," + gatewayId);
            (record ? completed : warmupCompleted).incrementAndGet();
            inFlight.decrementAndGet();
        }
    }

    /** Count a failure description; keeps at most FAILURE_SAMPLE_LIMIT distinct ones (the rest count under "(other)"). */
    static void sampleFailure(String description) {
        String key = description.length() > 200 ? description.substring(0, 200) : description;
        AtomicLong existing = failureSamples.get(key);
        if (existing == null && failureSamples.size() >= FAILURE_SAMPLE_LIMIT) {
            key = "(other)";
        }
        failureSamples.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
    }

    static String failureSummary() {
        return failureSamples.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue().get(), x.getValue().get()))
                .map(e -> e.getValue().get() + " x " + e.getKey())
                .collect(java.util.stream.Collectors.joining(" | "));
    }

    static void quiesceInFlight() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(200);
    }

    /** Submitted tasks can exist before inFlight increments; include that queued tail. */
    static void quiesceMeasuredClients() throws InterruptedException {
        if (CLIENT_DRAIN_SECONDS <= 0) throw new IllegalArgumentException("Invalid client drain deadline");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLIENT_DRAIN_SECONDS);
        while (completed.get() != scheduled.get() || inFlight.get() != 0) {
            if (System.nanoTime() >= deadline) throw new IllegalStateException("Measured client drain timed out");
            Thread.sleep(20);
        }
    }

    /** Idempotent setup entry the sibling scenarios reuse. */
    static void ensureSetup() throws Exception { setUpIdentityAndRegistry(); }

    // ── setup (HTTP-only, exactly what an operator would do) ──
    static void setUpIdentityAndRegistry() throws Exception {
        String auth = "Basic " + Base64.getEncoder().encodeToString(
                (ADMIN_USER + ":" + ADMIN_PASS).getBytes(StandardCharsets.UTF_8));
        JsonNode org = postJson(GATEWAY_A + "/admin/organizations", auth,
                Map.of("name", "load-org-" + System.currentTimeMillis(), "max_budget", 10_000), 201);
        String orgId = org.get("id").asText();
        JsonNode key = postJson(GATEWAY_A + "/admin/organizations/" + orgId + "/keys", auth,
                Map.of("label", "soak", "kind", "service", "budget_usd", 5_000,
                       "rate_limit_rpm", 1_000_000, "rate_limit_tpm", 1_000_000_000), 201);
        apiKey = key.get("key").asText();
        apiKeyId = java.util.UUID.fromString(key.get("id").asText());
        budgetMonth = java.time.YearMonth.now(java.time.ZoneOffset.UTC);
        // Discover the persisted rule instead of duplicating the gateway's UUID derivation.
        try (Connection pg = postgresConnection();
             var query = pg.prepareStatement("select id from limit_rules where amount = 'COST' "
                     + "and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = ? "
                     + "and count_by::jsonb = '[\"credential\"]'::jsonb "
                     + "and window_kind = 'CALENDAR' and window_unit = 'MONTH' "
                     + "and window_count = 1 and anchor_zone = 'UTC'")) {
            query.setString(1, apiKeyId.toString());
            try (ResultSet rules = query.executeQuery()) {
                if (!rules.next()) throw new IllegalStateException("issued key has no monthly cost rule");
                budgetRuleId = rules.getObject(1, java.util.UUID.class);
                if (rules.next()) throw new IllegalStateException("issued key has multiple matching cost rules");
            }
        }
        // The registry becomes DB-truth (version ≥ 1) — the soak runs the snapshot path, not the
        // seed. 409 = already registered by an earlier run against the same DB: fine, still DB-truth.
        postJsonTolerating409(GATEWAY_A + "/admin/registry/models", auth, Map.ofEntries(
                Map.entry("provider_name", "openai"),
                Map.entry("model_id", "gpt-load"),
                Map.entry("input_per1k", new BigDecimal("0.0002")),
                Map.entry("output_per1k", new BigDecimal("0.0006")),
                Map.entry("context_window", 128_000),
                // SOAK_TOKEN_ENCODING (e.g. cl100k_base): the model row declares its encoding, which is what lets the
                // gateway's tokenizer mode (POINTSMAN_TOKENS_MODE=tokenizer) count this model's prompts exactly - the
                // endurance profile's near-context cohort runs with it; unset, the row declares nothing (estimate mode).
                Map.entry("capabilities", env("SOAK_TOKEN_ENCODING", "").isBlank() ? Map.of()
                        : Map.of("token_encoding", env("SOAK_TOKEN_ENCODING", ""))),
                Map.entry("enabled", true)), 201);
        if (MIX != null && (MIX.share(MixedWorkload.Cohort.GRP_COST) > 0 || MIX.share(MixedWorkload.Cohort.SSE_GRP_COST) > 0
                || MIX.share(MixedWorkload.Cohort.GRP_BAL) > 0 || MIX.share(MixedWorkload.Cohort.SSE_GRP_BAL) > 0)) {
            registerSecondDeployment(auth);
        }
        log("setup done: org=%s key=%s… registry model gpt-load registered".formatted(orgId, apiKey.substring(0, 12)));
        Thread.sleep(1_500);   // let the registry.changed publish reach both instances
    }

    // ── heap floors (tightening #1) ──
    /** Force GC twice via jcmd on every gateway PID, settle, then read the summed heap gauge. */
    static long settledPostGcHeap(String base) throws Exception {
        for (String pid : Files.readAllLines(PIDS_FILE)) {
            if (pid.isBlank()) continue;
            for (int i = 0; i < 2; i++) {
                Process jcmd = new ProcessBuilder("jcmd", pid.trim(), "GC.run").inheritIO().start();
                requireCompletedGc(jcmd, pid.trim(), Duration.ofSeconds(30));
            }
        }
        Thread.sleep(5_000);
        return heapUsed(base);
    }

    /** A failed attach is not a measured post-GC floor. */
    static void requireCompletedGc(Process process, String pid, Duration timeout)
            throws IOException, InterruptedException {
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                throw new IOException("jcmd GC.run timed out for pid " + pid
                        + "; post-GC floor is unverified");
            }
            if (process.exitValue() != 0) {
                throw new IOException("jcmd GC.run failed for pid " + pid + " with exit "
                        + process.exitValue() + "; post-GC floor is unverified");
            }
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    /** A scraped metric, or the string NA when this scrape did not contain it. Never a default that reads as
     *  a healthy value: an absent gauge and a gauge observed at zero are different facts. */
    private static String promValue(java.util.Map<String, Double> seen, String key, String format) {
        Double v = seen.get(key);
        return v == null ? "NA" : format.formatted(v);
    }

    /**
     * Heap in use, or a THROW when the scrape carried no heap series at all. Returning the running total meant a
     * scrape containing nothing reported 0 bytes - a missing measurement presented as a measurement, and one that
     * would read as the healthiest possible heap. The post-GC floor comparisons are built on this, so a silent
     * zero would make a floor look like it had collapsed to nothing rather than like it had not been read.
     */
    static long heapUsed(String base) throws Exception {
        return parseHeap(get(base + "/actuator/prometheus"), base);
    }

    /**
     * The PARSE, separated from the fetch so the empty-scrape case is testable without a socket. A test that
     * pointed at a dead port exercised connection failure, not this rule, and stayed green when the rule was
     * removed - it looked like a pin and was not one.
     */
    static long parseHeap(String prom, String source) {
        long sum = 0;
        boolean seen = false;
        for (String line : prom.split("\n")) {
            if (line.startsWith("jvm_memory_used_bytes") && line.contains("area=\"heap\"")) {
                // THE SAME FINITENESS RULE AS THE SCRAPE LOOP. This kept its own bare parseDouble when finite()
                // was added next door, so a heap series of NaN totalled NaN into sum, set seen, and returned a
                // (long) cast of NaN - zero bytes - as a MEASURED heap. A test written for this caught it; the
                // first reading of that failure was that the test was wrong, and it was not.
                Double v = finite(line.substring(line.lastIndexOf(' ') + 1));
                if (v == null) {
                    continue;
                }
                sum += (long) v.doubleValue();
                seen = true;
            }
        }
        if (!seen) {
            throw new IllegalStateException("no jvm_memory_used_bytes{area=\"heap\"} series in the scrape of "
                    + source + ": the heap was not measured, which is not the same as a heap of zero");
        }
        return sum;
    }

    /** Scrapes that failed outright, per endpoint: a poll that threw recorded NOTHING, so an endpoint that stopped
     *  answering left no trace in the series and simply thinned it. Counted so coverage can be judged. */
    static final Map<String, AtomicLong> promScrapeFailures = new ConcurrentHashMap<>();
    static final Map<String, AtomicLong> promScrapeAttempts = new ConcurrentHashMap<>();

    static void pollPrometheus() {
        // PER ENDPOINT. This loop used to sit inside one try: a throw scraping gateway A abandoned the whole
        // poll, so B was never scraped either, and neither absence was recorded anywhere.
        for (String base : List.of(GATEWAY_A, GATEWAY_B)) {
            promScrapeAttempts.computeIfAbsent(base, k -> new AtomicLong()).incrementAndGet();
            try {
                pollOne(base);
            } catch (Exception e) {
                promScrapeFailures.computeIfAbsent(base, k -> new AtomicLong()).incrementAndGet();
                synchronized (promSeries) {
                    if (promSeries.isEmpty()) {
                        promSeries.add(PROM_HEADER);
                    }
                    // An explicit failed observation, so the gap is visible in the series rather than inferred
                    // from a missing row.
                    promSeries.add("%d,%s,SCRAPE_FAILED,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA".formatted(
                            System.currentTimeMillis(), base));
                }
                log("prometheus poll failed for " + base + ": " + e);
            }
        }
    }

    static final String PROM_HEADER = "epoch_ms,endpoint,heap_bytes,gc_pause_count,gc_pause_max_s,"
            + "hikari_pending,hikari_active,hikari_max,threads_live,open_fds,registry_version,"
            + "journal_pending,journal_delivered,journal_failures,journal_replay_failures,"
            + "process_uptime_s,heap_max_bytes,limits_reconcile_errors,stream_settlement_failures";

    private static void pollOne(String base) throws Exception {
                String prom = get(base + "/actuator/prometheus");
                // A METRIC THAT WAS NOT SCRAPED IS NOT A ZERO. hikariPending initialised to 0 and was written as
                // 0 whether or not the scrape contained it, so "pending was 0 in every sample" could only ever
                // support "no sample RECORDED a waiter" - not that every sample observed one absent. The file
                // already knew the difference: registryVersion used -9 as a sentinel. Presence is now tracked per
                // metric and a missing one is written NA, so an unread gauge can never read as healthy.
                java.util.Map<String, Double> seen = new java.util.HashMap<>();
                long heap = 0; boolean heapSeen = false;
                long heapMax = 0; boolean heapMaxSeen = false;
                for (String line : prom.split("\n")) {
                    // NON-FINITE IS NOT A READING. Prometheus emits NaN for an uninitialised summary and +Inf for
                    // an unbounded one; parseDouble takes both happily, and they were then stored, formatted and
                    // counted as observations. A NaN pending-connection gauge would have read as "observed".
                    Double v = finite(line.substring(line.lastIndexOf(' ') + 1));
                    if (v == null) {
                        continue;
                    }
                    if (line.startsWith("jvm_memory_used_bytes") && line.contains("area=\"heap\"")) {
                        heap += (long) v.doubleValue(); heapSeen = true;
                    } else if (line.startsWith("jvm_memory_max_bytes") && line.contains("area=\"heap\"")) {
                        if (v > 0) { heapMax += (long) v.doubleValue(); heapMaxSeen = true; }   // -1 = no ceiling for the pool
                    } else if (line.startsWith("process_uptime_seconds")) {
                        seen.put("uptime", v);
                    } else if (line.startsWith("pointsman_limits_engine_errors_total") && line.contains("stage=\"reconcile\"")) {
                        seen.merge("reconcileErrors", v, Double::sum);
                    } else if (line.startsWith("gateway_stream_settlement_failures")) {
                        seen.merge("settlementFailures", v, Math::max);
                    } else if (line.startsWith("jvm_gc_pause_seconds_count")) {
                        seen.merge("gcCount", v, Double::sum);
                    } else if (line.startsWith("jvm_gc_pause_seconds_max")) {
                        seen.merge("gcMax", v, Math::max);
                    } else if (line.startsWith("hikaricp_connections_pending")) {
                        seen.merge("hikariPending", v, Math::max);
                    } else if (line.startsWith("hikaricp_connections_active")) {
                        seen.merge("hikariActive", v, Math::max);
                    } else if (line.startsWith("hikaricp_connections_max")) {
                        seen.merge("hikariMax", v, Math::max);
                    } else if (line.startsWith("jvm_threads_live_threads")) {
                        seen.merge("threads", v, Math::max);
                    } else if (line.startsWith("process_files_open_files")) {
                        seen.merge("openFds", v, Math::max);
                    } else if (line.startsWith("gateway_usage_journal_pending")) {
                        // JOURNAL BACKLOG, SAMPLED DURING THE RUN. Convergence after drain says the backlog
                        // emptied at the end; it says nothing about whether it grew without bound in the middle,
                        // which is the shape a replay that cannot keep up actually has.
                        seen.merge("journalPending", v, Math::max);
                    } else if (line.startsWith("gateway_usage_journal_delivered")) {
                        seen.merge("journalDelivered", v, Math::max);
                    } else if (line.startsWith("gateway_usage_journal_replay_failures")) {
                        seen.merge("journalReplayFailures", v, Math::max);
                    } else if (line.startsWith("gateway_usage_journal_failures")) {
                        seen.merge("journalFailures", v, Math::max);
                    } else if (line.startsWith("gateway_registry_version")) {
                        seen.put("registryVersion", v);
                    }
                }
                synchronized (promSeries) {
                    if (promSeries.isEmpty()) {
                        promSeries.add(PROM_HEADER);
                    }
                    promSeries.add("%d,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s".formatted(
                            System.currentTimeMillis(), base,
                            heapSeen ? String.valueOf(heap) : "NA",
                            promValue(seen, "gcCount", "%.0f"), promValue(seen, "gcMax", "%.3f"),
                            promValue(seen, "hikariPending", "%.0f"), promValue(seen, "hikariActive", "%.0f"),
                            promValue(seen, "hikariMax", "%.0f"), promValue(seen, "threads", "%.0f"),
                            promValue(seen, "openFds", "%.0f"), promValue(seen, "registryVersion", "%.0f"),
                            promValue(seen, "journalPending", "%.0f"), promValue(seen, "journalDelivered", "%.0f"),
                            promValue(seen, "journalFailures", "%.0f"),
                            promValue(seen, "journalReplayFailures", "%.0f"),
                            promValue(seen, "uptime", "%.0f"), heapMaxSeen ? String.valueOf(heapMax) : "NA",
                            promValue(seen, "reconcileErrors", "%.0f"), promValue(seen, "settlementFailures", "%.0f")));
                }
                for (String required : REQUIRED_METRICS) {
                    if (!seen.containsKey(required)) {
                        promMissing.computeIfAbsent(missingKey(base, required), k -> new AtomicLong())
                                .incrementAndGet();
                    }
                }
                if (!heapSeen) {
                    promMissing.computeIfAbsent(missingKey(base, "heap"), k -> new AtomicLong()).incrementAndGet();
                }
    }

    /** A finite reading, or null when the scrape carried NaN, an infinity, or something unparseable. */
    static Double finite(String raw) {
        try {
            double d = Double.parseDouble(raw);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    /** The metrics a resource claim rests on. A run that did not observe these did not measure them, whatever
     *  its traffic and accounting did. */
    static final List<String> REQUIRED_METRICS =
            List.of("hikariPending", "hikariActive", "hikariMax", "threads", "openFds");

    /** Absences keyed by ENDPOINT and metric, so one replica's blindness cannot hide behind the other's health. */
    static final Map<String, AtomicLong> promMissing = new ConcurrentHashMap<>();
    static String missingKey(String base, String metric) { return base + "|" + metric; }

    /** The poll cadence, so expected sample counts are derived from it rather than guessed. */
    static final int POLL_INTERVAL_SECONDS = 15;

    /**
     * Why the telemetry cannot back a resource claim, or null when it can.
     *
     * <p>THREE THINGS THIS HAD WRONG, each of which let missing evidence read as healthy:
     *
     * <ol>
     *   <li>It summed attempts across BOTH endpoints, so a replica that stopped answering entirely was diluted by
     *       the one that did not. Coverage is now judged per replica and the worst one decides.</li>
     *   <li>It measured failures as a fraction of ATTEMPTS, and attempts only increment when the poller runs. A
     *       poller that died after one successful scrape produced 1/1 = perfect coverage for a four-hour window.
     *       Attempts are now compared against what the cadence SHOULD have produced over the measured window.</li>
     *   <li>Nothing rejected non-finite readings. Prometheus legitimately emits NaN and +Inf; those were parsed,
     *       stored and formatted as observations. They are now counted as absences at the parse.</li>
     * </ol>
     */
    static String telemetryFailure(long windowSeconds) {
        if (promScrapeAttempts.isEmpty()) {
            return "no prometheus scrape was ever attempted, so no resource evidence exists";
        }
        long expected = windowSeconds > 0 ? Math.max(1, windowSeconds / POLL_INTERVAL_SECONDS) : 0;
        List<String> problems = new java.util.ArrayList<>();
        for (Map.Entry<String, AtomicLong> e : promScrapeAttempts.entrySet()) {
            String base = e.getKey();
            long attempts = e.getValue().get();
            if (attempts == 0) {
                problems.add(base + " was never scraped");
                continue;
            }
            // SPARSENESS: did the poller keep running for the whole window, or stop early and leave a perfect
            // record of the few samples it managed?
            if (expected > 0) {
                double coverage = 100.0 * attempts / expected;
                if (coverage < MIN_SAMPLE_COVERAGE_PERCENT) {
                    problems.add("%s produced %d of about %d expected samples (%.0f%% of the window, need %.0f%%)"
                            .formatted(base, attempts, expected, coverage, MIN_SAMPLE_COVERAGE_PERCENT));
                    continue;
                }
            }
            long failed = promScrapeFailures.getOrDefault(base, new AtomicLong()).get();
            double failedPct = 100.0 * failed / attempts;
            if (failedPct > MAX_MISSING_PERCENT) {
                problems.add("%s: %.1f%% of scrapes failed (%d of %d), above the %.0f%% allowed"
                        .formatted(base, failedPct, failed, attempts, MAX_MISSING_PERCENT));
                continue;
            }
            for (String metric : REQUIRED_METRICS) {
                long missing = promMissing.getOrDefault(missingKey(base, metric), new AtomicLong()).get();
                double missingPct = 100.0 * missing / attempts;
                if (missingPct > MAX_MISSING_PERCENT) {
                    problems.add("%s: %s absent or unusable in %.1f%% of scrapes"
                            .formatted(base, metric, missingPct));
                }
            }
            long heapMissing = promMissing.getOrDefault(missingKey(base, "heap"), new AtomicLong()).get();
            if (100.0 * heapMissing / attempts > MAX_MISSING_PERCENT) {
                problems.add("%s: heap absent or unusable in %.1f%% of scrapes"
                        .formatted(base, 100.0 * heapMissing / attempts));
            }
        }
        return problems.isEmpty() ? null
                : "resource telemetry cannot support a claim: " + String.join("; ", problems);
    }

    /** How much of a required series may be missing before its absence invalidates the resource claim. */
    static final double MAX_MISSING_PERCENT =
            Double.parseDouble(env("SOAK_MAX_MISSING_TELEMETRY_PERCENT", "1.0"));

    /** How much of the measured window must actually have been sampled. A run that scraped twice and stopped has
     *  a flawless failure rate and no evidence; this is the bound that says so. */
    static final double MIN_SAMPLE_COVERAGE_PERCENT =
            Double.parseDouble(env("SOAK_MIN_TELEMETRY_COVERAGE_PERCENT", "90.0"));

    // ── the performance and resource gates (17 September): each judged on its own, each reported on its own ──

    /** p99 per cohort key ("all" for the single-cohort soak) against that key's bound. Null = passes. */
    static String latencyFailure(Map<String, Long> p99MsByCohort) {
        if (p99MsByCohort.isEmpty()) return "no successful request latency was measured";
        List<String> problems = new ArrayList<>();
        p99MsByCohort.forEach((cohort, p99) -> {
            long limit = latencyLimitMs(cohort);
            if (p99 > limit) problems.add("%s p99 %d ms above %d ms".formatted(cohort, p99, limit));
        });
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    static long latencyLimitMs(String cohort) {
        return cohort.equals(MixedWorkload.Cohort.SSE_SLOW.name().toLowerCase(java.util.Locale.ROOT))
                ? SLOW_READER_P99_MAX_MS : P99_MAX_MS;
    }

    /** The measured p99s: one per cohort under a mix, or "all" for the single-cohort soak; empty when nothing was measured. */
    static Map<String, Long> measuredP99s() {
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        if (MIX == null) {
            synchronized (latencies) {
                if (latencies.getTotalCount() > 0) out.put("all", latencies.getValueAtPercentile(99) / 1000);
            }
            return out;
        }
        for (MixedWorkload.Cohort c : MixedWorkload.Cohort.values()) {
            if (MIX.share(c) == 0) continue;
            Histogram h = cohortLatencies.get(c);
            if (h == null) continue;
            synchronized (h) {
                if (h.getTotalCount() > 0) out.put(c.name().toLowerCase(java.util.Locale.ROOT), h.getValueAtPercentile(99) / 1000);
            }
        }
        return out;
    }

    /** One replica's heap: floor growth within the bound, and the end floor leaving the required headroom under a
     *  ceiling that was actually observed. Null = passes. */
    static String heapFailure(String replica, long warmupFloor, long endFloor, Long heapCeiling) {
        List<String> problems = new ArrayList<>();
        long growth = endFloor - warmupFloor;
        if (growth > HEAP_FLOOR_GROWTH_MAX_MB * 1024L * 1024L) {
            problems.add("%s post-GC floor grew %s (%s -> %s), above %d MB".formatted(
                    replica, mb(growth), mb(warmupFloor), mb(endFloor), HEAP_FLOOR_GROWTH_MAX_MB));
        }
        if (heapCeiling == null || heapCeiling <= 0) {
            problems.add("%s heap ceiling was not observed (jvm_memory_max_bytes), so headroom cannot be judged".formatted(replica));
        } else {
            double freePercent = 100.0 * (heapCeiling - endFloor) / heapCeiling;
            if (freePercent < HEAP_HEADROOM_MIN_PERCENT) {
                problems.add("%s end floor %s leaves %.0f%% of the %s ceiling free, below %.0f%%".formatted(
                        replica, mb(endFloor), freePercent, mb(heapCeiling), HEAP_HEADROOM_MIN_PERCENT));
            }
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    /** The counters a clean soak must observe on every replica and must not see rise. Column name -> what it is. */
    static final Map<String, String> FAILURE_COUNTERS = new java.util.LinkedHashMap<>(Map.of(
            "limits_reconcile_errors", "pointsman_limits_engine_errors_total{stage=\"reconcile\"}",
            "journal_replay_failures", "gateway_usage_journal_replay_failures_total",
            "stream_settlement_failures", "gateway_stream_settlement_failures_total"));

    /**
     * Per replica over the measured window, from the retained series: the process did not restart (uptime never
     * fell), no counter reset (GC count, journal deliveries and the failure counters never fell), and each
     * accounting-failure counter was OBSERVED, from a baseline at the start of the window, and did not rise beyond
     * MAX_UNEXPECTED_FAILURES. Every reading must be PRESENT in at least STABILITY_MIN_OBSERVATION_PERCENT of the
     * replica's samples: until 18 September uptime, GC count and journal deliveries could all be NA in every sample
     * and the gate passed, because a null reading was skipped rather than counted as missing. A counter absent from
     * every scrape is not a zero; a counter first seen late has no baseline. Null = passes.
     */
    static String stabilityFailure(List<String> series, long windowStartMs) {
        if (series.isEmpty()) return "no resource series was retained";
        String[] header = series.get(0).split(",", -1);
        Map<String, Integer> col = new java.util.HashMap<>();
        for (int i = 0; i < header.length; i++) col.put(header[i], i);
        for (String needed : List.of("epoch_ms", "endpoint", "heap_bytes", "gc_pause_count", "journal_delivered", "process_uptime_s")) {
            if (!col.containsKey(needed)) return "resource series lacks the column '" + needed + "'";
        }
        Map<String, String> monotonic = new java.util.LinkedHashMap<>();
        monotonic.put("process_uptime_s", "uptime");
        monotonic.put("gc_pause_count", "GC count");
        monotonic.put("journal_delivered", "journal deliveries");
        List<String> problems = new ArrayList<>();
        for (String endpoint : List.of(GATEWAY_A, GATEWAY_B)) {
            List<String[]> rows = new ArrayList<>();
            for (String line : series.subList(1, series.size())) {
                String[] r = line.split(",", -1);
                if (r.length != header.length || !r[col.get("endpoint")].equals(endpoint)) continue;
                if (r[col.get("heap_bytes")].equals("SCRAPE_FAILED")) continue;
                try {
                    if (Long.parseLong(r[col.get("epoch_ms")]) < windowStartMs) continue;
                } catch (NumberFormatException e) {
                    continue;
                }
                rows.add(r);
            }
            if (rows.size() < 2) {
                problems.add(endpoint + ": fewer than two usable samples in the measured window");
                continue;
            }
            // Presence first: a reading skipped is a reading missing, and the share missing is judged per series.
            Map<String, String> readings = new java.util.LinkedHashMap<>(monotonic);
            for (Map.Entry<String, String> counter : FAILURE_COUNTERS.entrySet()) readings.put(counter.getKey(), counter.getValue());
            for (Map.Entry<String, String> reading : readings.entrySet()) {
                Integer index = col.get(reading.getKey());
                int observed = 0;
                if (index != null) for (String[] r : rows) if (finite(r[index]) != null) observed++;
                if (observed == 0) {
                    problems.add("%s: %s never observed in the window (absent from every scrape; not a zero)".formatted(endpoint, reading.getValue()));
                } else if (observed < 2 || observed * 100.0 < rows.size() * STABILITY_MIN_OBSERVATION_PERCENT) {
                    problems.add("%s: %s observed in %d of %d samples, below %.0f%% (a missing reading is not a healthy one)"
                            .formatted(endpoint, reading.getValue(), observed, rows.size(), STABILITY_MIN_OBSERVATION_PERCENT));
                }
            }
            // Then the values: nothing that only ever grows may fall inside the window.
            for (Map.Entry<String, String> reading : readings.entrySet()) {
                Integer index = col.get(reading.getKey());
                if (index == null) continue;
                Double previous = null;
                for (String[] r : rows) {
                    Double v = finite(r[index]);
                    if (v == null) continue;
                    if (previous != null && v < previous) {
                        problems.add(reading.getKey().equals("process_uptime_s")
                                ? "%s: the process restarted inside the window (uptime fell %.0f s -> %.0f s)".formatted(endpoint, previous, v)
                                : "%s: a counter reset inside the window (%s fell %.0f -> %.0f)".formatted(endpoint, reading.getValue(), previous, v));
                        break;
                    }
                    previous = v;
                }
            }
            // Then the deltas: each failure counter against a baseline taken at the start of the window.
            for (Map.Entry<String, String> counter : FAILURE_COUNTERS.entrySet()) {
                Integer index = col.get(counter.getKey());
                if (index == null) continue;
                Double first = null, last = null;
                int firstAt = -1;
                for (int i = 0; i < rows.size(); i++) {
                    Double v = finite(rows.get(i)[index]);
                    if (v == null) continue;
                    if (first == null) { first = v; firstAt = i; }
                    last = v;
                }
                if (first == null) continue;   // already reported as never observed
                if (firstAt >= STABILITY_BASELINE_WITHIN_SAMPLES) {
                    problems.add("%s: %s has no baseline in the first %d samples of the window (first observed at sample %d); a delta without a baseline is not a delta"
                            .formatted(endpoint, counter.getValue(), STABILITY_BASELINE_WITHIN_SAMPLES, firstAt + 1));
                } else if (last - first > MAX_UNEXPECTED_FAILURES) {
                    problems.add("%s: %s rose by %.0f in the window (allowed %d)".formatted(endpoint, counter.getValue(), last - first, MAX_UNEXPECTED_FAILURES));
                }
            }
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    /** The last observed heap ceiling for one replica, or null when no scrape carried it. */
    static Long heapCeiling(List<String> series, String endpoint) {
        if (series.isEmpty()) return null;
        String[] header = series.get(0).split(",", -1);
        int e = -1, h = -1;
        for (int i = 0; i < header.length; i++) {
            if (header[i].equals("endpoint")) e = i;
            if (header[i].equals("heap_max_bytes")) h = i;
        }
        if (e < 0 || h < 0) return null;
        Long ceiling = null;
        for (String line : series.subList(1, series.size())) {
            String[] r = line.split(",", -1);
            if (r.length != header.length || !r[e].equals(endpoint)) continue;
            Double v = finite(r[h]);
            if (v != null && v > 0) ceiling = (long) v.doubleValue();
        }
        return ceiling;
    }

    static String joinProblems(String... problems) {
        List<String> present = new ArrayList<>();
        for (String p : problems) if (p != null) present.add(p);
        return present.isEmpty() ? null : String.join("; ", present);
    }

    // ── drain-then-assert (tightening #2) ──
    record LedgerSnapshot(long rows, BigDecimal costSum, long budgetKeyMicros) { }
    record DrainResult(boolean converged, long seconds, LedgerSnapshot end) { }

    static LedgerSnapshot ledgerSnapshot() throws Exception {
        try (Connection pg = postgresConnection();
             ResultSet rs = pg.createStatement().executeQuery(
                     "select count(*), coalesce(sum(cost_usd), 0) from usage_events")) {
            rs.next();
            return new LedgerSnapshot(rs.getLong(1), rs.getBigDecimal(2), budgetKeyScopeMicros());
        }
    }

    static DrainResult drainUsageEvents() throws Exception {
        long start = System.currentTimeMillis();
        boolean converged = drainUntilStable();
        return new DrainResult(converged, (System.currentTimeMillis() - start) / 1000, ledgerSnapshot());
    }

    /** Polls usage_events until the row count is stable for DRAIN_STABLE_SECONDS - and, when the reservation manifest's
     *  tables exist (slice S4b), until no OWED or APPLYING operation remains: the applier runs the Redis adjustment AFTER
     *  the settlement transaction, so the store-agreement check below must not read the counter before it has. Loud on
     *  timeout. */
    static boolean drainUntilStable() throws Exception {
        try (Connection pg = postgresConnection()) {
            long lastCount = -1, stableSince = System.currentTimeMillis(), start = stableSince;
            boolean manifest;
            try (ResultSet rs = pg.createStatement().executeQuery("select to_regclass('public.counter_reservation') is not null")) {
                rs.next(); manifest = rs.getBoolean(1);
            }
            while (true) {
                long now = System.currentTimeMillis();
                long count;
                try (ResultSet rs = pg.createStatement().executeQuery("select count(*) from usage_events")) {
                    rs.next(); count = rs.getLong(1);
                }
                if (manifest) {
                    long owed;
                    try (ResultSet rs = pg.createStatement().executeQuery(
                            "select count(*) from counter_reservation where apply_state in ('OWED', 'APPLYING')")) {
                        rs.next(); owed = rs.getLong(1);
                    }
                    if (owed > 0) count = -2 - owed;   // owed work is movement: never stable while it remains
                }
                if (count == lastCount) {
                    if (now - stableSince >= DRAIN_STABLE_SECONDS * 1000L) return true;
                } else {
                    lastCount = count; stableSince = now;
                }
                if (now - start > DRAIN_TIMEOUT_SECONDS * 1000L) {
                    log("DRAIN TIMEOUT — usage_events still moving after %ds (possible dropped-write bug)"
                            .formatted(DRAIN_TIMEOUT_SECONDS));
                    return false;
                }
                Thread.sleep(2_000);
            }
        }
    }

    /** Package-private: {@link FaultScenario} seeds and reads the ledger through the same connection settings. */
    static Connection postgresConnection() throws SQLException {
        return DriverManager.getConnection(PG_URL, PG_USER, PG_PASSWORD);
    }

    /**
     * The issued key's actual cost-rule counters, in micro-USD. The old rl:fw namespace
     * belongs to the retired budget path. Scan only this credential and rule, deduplicate
     * SCAN results, and refuse a monthly reset crossing rather than compare different windows.
     */
    static long budgetKeyScopeMicros() {
        if (budgetRuleId == null || apiKeyId == null
                || !java.time.YearMonth.now(java.time.ZoneOffset.UTC).equals(budgetMonth)) {
            throw new IllegalStateException("budget rule not initialized or monthly window changed during run");
        }
        if (COUNTER_SCAN_COUNT < 1) throw new IllegalArgumentException("COUNTER_SCAN_COUNT must be positive");
        try (RedisClient client = RedisClient.create(REDIS_URI);
             var connection = client.connect()) {
            RedisCommands<String, String> redis = connection.sync();
            var args = io.lettuce.core.ScanArgs.Builder.matches(
                    "*:limitrule:" + budgetRuleId + ":credential=" + apiKeyId + ":*").limit(COUNTER_SCAN_COUNT);
            var keys = new java.util.HashSet<String>();
            io.lettuce.core.ScanCursor cursor = io.lettuce.core.ScanCursor.INITIAL;
            do {
                var page = redis.scan(cursor, args);
                keys.addAll(page.getKeys());
                cursor = page;
            } while (!cursor.isFinished());
            long sum = 0;
            for (String key : keys) {
                // Slice S4a: the applier's dedupe markers live beside their counter as SETS named
                // <counter>:applied:<bucket>; they match this scan and are not balances (the third S4b
                // in-line attempt aborted here on a GET of a set).
                if (key.contains(":applied:") || !"string".equals(redis.type(key))) continue;
                String v = redis.get(key);
                if (v != null) sum = Math.addExact(sum, Long.parseLong(v));
            }
            return sum;
        } catch (Exception e) {
            throw new IllegalStateException("budget counter read failed", e);
        }
    }

    // ── report ──
    static final class Report {
        final Instant soakStart; final long total2xx; final DrainResult drain; final LedgerSnapshot baseline;
        final long wfA, wfB, efA, efB; final boolean pass;
        final boolean successfulTraffic;
        final long unfinishedRequests;
        final BigDecimal expectedCost;
        final long rowsDelta; final BigDecimal costDelta; final long budgetDeltaMicros;
        final LoadCounts load; final String loadProblem;
        /** Why the resource telemetry cannot back a claim, or null. Kept beside loadProblem because it gates the
         *  verdict the same way: a run that measured no connections, threads or descriptors has traffic evidence
         *  and accounting evidence, but no resource evidence, and must not read as though it had all three. */
        final String telemetryProblem;
        /** Why the client side of the correlation cannot be trusted, or null. Gates the verdict for the same
         *  reason telemetryProblem does: a run that retained no client outcomes cannot be reconciled against the
         *  ledger at all, and must not read as though its accounting had been checked. */
        final String outcomeProblem;
        /** Mixed workload only: a configured cohort whose defining behaviour was not observed often enough. */
        final String cohortProblem;
        /** The profile's performance and resource criteria, each on its own: p99 per cohort; post-GC floor growth and
         *  headroom per replica; no restart, counter reset or accounting-failure increase per replica. */
        final String latencyProblem;
        final String heapProblem;
        final String stabilityProblem;
        final Map<String, Long> p99ByCohort;

        Report(Instant soakStart, long total2xx, DrainResult drain, LedgerSnapshot baseline,
               long wfA, long wfB, long efA, long efB) {
            this(soakStart, total2xx, drain, baseline, wfA, wfB, efA, efB,
                    LoadCounts.observed(statusCounts.values().stream().mapToLong(AtomicLong::get).sum()));
        }

        Report(Instant soakStart, long total2xx, DrainResult drain, LedgerSnapshot baseline,
               long wfA, long wfB, long efA, long efB, LoadCounts load) {
            this.load = load;
            this.loadProblem = loadFailure(load.expectedScheduled(), load.scheduled(), load.started(), load.completed());
            this.soakStart = soakStart; this.total2xx = total2xx; this.drain = drain; this.baseline = baseline;
            this.wfA = wfA; this.wfB = wfB; this.efA = efA; this.efB = efB;
            this.expectedCost = COST_PER_CALL.multiply(BigDecimal.valueOf(total2xx)).setScale(6, RoundingMode.HALF_UP);
            this.rowsDelta = drain.end().rows() - baseline.rows();
            this.costDelta = drain.end().costSum().subtract(baseline.costSum());
            this.budgetDeltaMicros = drain.end().budgetKeyMicros() - baseline.budgetKeyMicros();
            long observed = statusCounts.values().stream().mapToLong(AtomicLong::get).sum();
            boolean exact;
            if (MIX == null) {
                exact = drain.converged
                        && rowsDelta == total2xx
                        && costDelta.compareTo(expectedCost) == 0
                        && budgetDeltaMicros == expectedCost.movePointRight(6).longValueExact();
                this.successfulTraffic = total2xx > 0 && observed == total2xx;
                this.cohortProblem = null;
            } else {
                // Mixed cohorts have no single per-call cost: cache hits are free and a disconnected stream is charged an
                // estimate. What must still hold in-process is that the two independent stores agree - the key's budget
                // counter moved by exactly what the ledger charged. Row-level accounting (every served request settled
                // once, every charge equal to its attempt, each cohort settled the way the gateway documents) is the
                // reconciliation's verdict over the retained evidence, which gates the driver.
                exact = drain.converged
                        && costDelta.movePointRight(6).compareTo(BigDecimal.valueOf(budgetDeltaMicros)) == 0;
                this.successfulTraffic = total2xx > 0 && nonCancelFailures.get() == 0;
                Map<MixedWorkload.Cohort, long[]> counts = new java.util.EnumMap<>(MixedWorkload.Cohort.class);
                cohortCounts.forEach((c, v) -> counts.put(c, new long[] {v[0].get(), v[1].get()}));
                this.cohortProblem = MixedWorkload.cohortFailure(MIX, counts);
            }
            this.unfinishedRequests = inFlight.get();
            // TELEMETRY COVERAGE IS A GATE, not a decoration. The verdict tested traffic, accounting and drain and
            // never looked at whether the resource series existed, so a run could pass having measured no heap, no
            // connections, no threads and no descriptors - and then be quoted for its resource behaviour. Traffic
            // and accounting results are unaffected by this; what it bounds is what the RESOURCE evidence proves.
            this.telemetryProblem = telemetryFailure(
                    java.time.Duration.between(soakStart, java.time.Instant.now()).toSeconds());
            this.outcomeProblem = OutcomeLog.problem();
            this.p99ByCohort = measuredP99s();
            this.latencyProblem = latencyFailure(p99ByCohort);
            List<String> series;
            synchronized (promSeries) { series = new ArrayList<>(promSeries); }
            this.heapProblem = joinProblems(heapFailure("A", wfA, efA, heapCeiling(series, GATEWAY_A)),
                    heapFailure("B", wfB, efB, heapCeiling(series, GATEWAY_B)));
            this.stabilityProblem = stabilityFailure(series, soakStart.toEpochMilli());
            this.pass = exact && successfulTraffic && unfinishedRequests == 0
                    && loadProblem == null && telemetryProblem == null && outcomeProblem == null && cohortProblem == null
                    && latencyProblem == null && heapProblem == null && stabilityProblem == null;
        }

        void print() {
            Histogram h; synchronized (latencies) { h = latencies.copy(); }
            log("──────────── SOAK RESULT ────────────");
            log("client outcomes retained: %d rows%s".formatted(OutcomeLog.written(),
                    outcomeProblem == null ? "" : "  <- " + outcomeProblem));
            log("load: expected=%d scheduled=%d started=%d completed=%d successful(2xx)=%d ledger rows=%d%s".formatted(
                    load.expectedScheduled(), load.scheduled(), load.started(), load.completed(), total2xx, rowsDelta,
                    loadProblem == null ? "" : "  <- " + loadProblem));
            log("observed traffic successful=%s; unfinished requests=%d"
                    .formatted(successfulTraffic, unfinishedRequests));
            log("requests recorded: %d  (2xx=%d, statuses=%s, X-Cache=%s)".formatted(
                    h.getTotalCount(), total2xx, statusCounts, cacheHeaderCounts));
            log("latency  p50=%.1fms  p99=%.1fms  p99.9=%.1fms  max=%.1fms".formatted(
                    h.getValueAtPercentile(50) / 1000.0, h.getValueAtPercentile(99) / 1000.0,
                    h.getValueAtPercentile(99.9) / 1000.0, h.getMaxValue() / 1000.0));
            log("latency by cohort (p99 ms / bound): " + (p99ByCohort.isEmpty() ? "none measured" : p99ByCohort.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue() + "/" + latencyLimitMs(e.getKey()))
                    .collect(java.util.stream.Collectors.joining(" ")))
                    + (latencyProblem == null ? "" : "  <- " + latencyProblem));
            log("post-GC floor A: %s → %s (Δ %s)   B: %s → %s (Δ %s)%s".formatted(
                    mb(wfA), mb(efA), mb(efA - wfA), mb(wfB), mb(efB), mb(efB - wfB),
                    heapProblem == null ? "" : "  <- " + heapProblem));
            log("stability (restarts, counter resets, accounting-failure counters per replica): "
                    + (stabilityProblem == null ? "clean" : "<- " + stabilityProblem));
            log("drain: converged=%s in %ds".formatted(drain.converged, drain.seconds));
            log("telemetry: %d scrape attempts, %d failed%s".formatted(
                    promScrapeAttempts.values().stream().mapToLong(AtomicLong::get).sum(),
                    promScrapeFailures.values().stream().mapToLong(AtomicLong::get).sum(),
                    telemetryProblem == null ? "; required metrics covered" : "  <- " + telemetryProblem));
            if (!failureSamples.isEmpty()) {
                log("failures (both phases): " + failureSummary());
            }
            if (MIX == null) {
                log("exactness (Δ vs warmup baseline): rows %d/%d · cost %s/%s · budget %dµ$/%dµ$".formatted(
                        rowsDelta, total2xx, costDelta.toPlainString(), expectedCost.toPlainString(),
                        budgetDeltaMicros, expectedCost.movePointRight(6).longValueExact()));
            } else {
                log("mixed: non-cancel responses outside 2xx=%d; store agreement (Δ): ledger cost %s = %sµ$ vs budget %dµ$; ledger rows Δ %d"
                        .formatted(nonCancelFailures.get(), costDelta.toPlainString(),
                                costDelta.movePointRight(6).toPlainString(), budgetDeltaMicros, rowsDelta));
                for (MixedWorkload.Cohort c : MixedWorkload.Cohort.values()) {
                    if (MIX.share(c) == 0) continue;
                    AtomicLong[] v = cohortCounts.get(c);
                    log("cohort %-11s share=%d%% requests=%d exercised=%d (need %.0f%%)".formatted(
                            c.name().toLowerCase(java.util.Locale.ROOT), MIX.share(c), v == null ? 0 : v[0].get(),
                            v == null ? 0 : v[1].get(), MixedWorkload.minimumExercisedShare(c) * 100));
                }
                if (cohortProblem != null) log("cohorts NOT exercised: " + cohortProblem);
            }
            log("VERDICT: " + (pass ? "PASS" : "FAIL"));
        }

        void appendBaselineMd() throws IOException {
            Histogram h; synchronized (latencies) { h = latencies.copy(); }
            String sha = "";
            try {
                Process p = new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start();
                sha = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            } catch (Exception ignored) { }
            String md = """

            ## Scenario 1 — steady-state soak · %s

            | | |
            |---|---|
            | gateway commit | `%s` |
            | host | %s · %d visible CPUs (the generator's view; shared vCPU on cloud plans) · gateway JVMs `-Xmx512m` ×2 on the host, PG/Redis/WireMock in Docker |
            | load | open-loop %d RPS · warmup %d min (discarded) · soak %d min · repeat %d%% |
            | provider stub | lognormal median 250 ms σ 0.4 · 25 in / 50 out tokens |
            | recorded requests | %d (2xx %d · statuses %s · X-Cache %s) |
            | latency | p50 %.1f ms · p99 %.1f ms · p99.9 %.1f ms · max %.1f ms |
            | post-GC heap floor A | %s → %s (Δ %s) |
            | post-GC heap floor B | %s → %s (Δ %s) |
            | drain | converged=%s in %d s |
            | counter exactness (Δ) | usage_events %d/%d · cost %s vs %s · budget %d/%d µ$ |
            | verdict | **%s** |

            Raw prometheus series: `load-test/out/prom-series.csv`. GC logs: `load-test/out/gc-808*.log`.
            """.formatted(
                    Instant.now(), sha,
                    System.getProperty("os.name") + " " + System.getProperty("os.version"),
                    Runtime.getRuntime().availableProcessors(),
                    RPS, WARMUP_MIN, SOAK_MIN, REPEAT_PCT,
                    h.getTotalCount(), total2xx, statusCounts, cacheHeaderCounts,
                    h.getValueAtPercentile(50) / 1000.0, h.getValueAtPercentile(99) / 1000.0,
                    h.getValueAtPercentile(99.9) / 1000.0, h.getMaxValue() / 1000.0,
                    mb(wfA), mb(efA), mb(efA - wfA), mb(wfB), mb(efB), mb(efB - wfB),
                    drain.converged, drain.seconds,
                    rowsDelta, total2xx, costDelta.toPlainString(), expectedCost.toPlainString(),
                    budgetDeltaMicros, expectedCost.movePointRight(6).longValueExact(),
                    pass ? "PASS" : "FAIL");
            if (!Files.exists(BASELINE_MD)) {
                Files.writeString(BASELINE_MD, "# Performance baseline (local, relative)\n"
                        + "\nRepeatable local soak numbers — RELATIVE baselines Phase 2 is diffed against, "
                        + "never absolute throughput claims. Harness: `load-test/` (see its README).\n");
            }
            Files.writeString(BASELINE_MD, md, StandardOpenOption.APPEND);
            log("baseline appended to " + BASELINE_MD);
        }
    }

    /** 10 pseudo-random tokens from a 50k synthetic vocab — semantically disjoint under hashing. */
    static String randomPrompt(long n) {
        java.util.Random rng = new java.util.Random(n * 2654435761L);
        StringBuilder sb = new StringBuilder("soak ");
        for (int i = 0; i < 10; i++) {
            sb.append('w').append(rng.nextInt(50_000)).append(' ');
        }
        return sb.toString().trim();
    }

    /** A fixed 50-prompt repeated set (only used when REPEAT_PCT > 0 — changes cost arithmetic). */
    static String repeatPrompt(long slot) {
        return randomPrompt(-1000 - slot);
    }

    // ── plumbing ──
    static void waitForHealth(String base) throws Exception {
        for (int i = 0; i < 60; i++) {
            try {
                if (get(base + "/actuator/health").contains("UP")) { log(base + " UP"); return; }
            } catch (Exception ignored) { }
            Thread.sleep(2_000);
        }
        throw new IllegalStateException(base + " never became healthy");
    }

    /** Timeout + one retry: a pooled keep-alive the server just closed must not park us forever. */
    static String get(String url) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return HTTP.send(HttpRequest.newBuilder(URI.create(url))
                                .timeout(Duration.ofSeconds(10)).GET().build(),
                        HttpResponse.BodyHandlers.ofString()).body();
            } catch (Exception e) {
                last = e;
                Thread.sleep(1_000);
            }
        }
        throw last;
    }

    /**
     * The adaptive packet's second deployment of the one stub model: provider {@code openai-b}, an
     * {@code openai_compatible} row at {@code SOAK_PROVIDER_B_BASE_URL} (the same stub's host under /b: the client
     * appends /v1/chat/completions, so the base carries no /v1 - rehearsal ar3 sent /b/v1/v1) with the fixture's
     * OpenAI credential, carrying the {@code openai} row's quirks, headers and timeout. The groups name (openai,
     * gpt-load) and (openai-b, gpt-load); the model row's price serves both, so every group call costs what the
     * reconciler expects of one stub call. (The {@code openai} row is code-backed: its client is configured from the
     * environment, so a second {@code openai} row would not reach a second endpoint.)
     */
    static void registerSecondDeployment(String auth) throws Exception {
        String base = env("SOAK_PROVIDER_B_BASE_URL", "");
        if (base.isBlank()) throw new IllegalStateException("group cohorts need SOAK_PROVIDER_B_BASE_URL (the stub's /b base)");
        HttpResponse<String> got = HTTP.send(HttpRequest.newBuilder(URI.create(GATEWAY_A
                        + "/admin/registry/providers/entry?name=openai")).timeout(Duration.ofSeconds(15))
                .header("Authorization", auth).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (got.statusCode() != 200) throw new IllegalStateException("GET provider openai -> " + got.statusCode());
        postJsonTolerating409(GATEWAY_A + "/admin/registry/providers", auth,
                secondDeploymentBody(JSON.readTree(got.body()), base), 201);
        log("adaptive packet: provider openai-b registered at " + base + " (a copy of openai)");
    }

    /**
     * The openai-b row. A JSON null is never copied as text - rehearsal ar2 copied {@code credential_ref: null} as the
     * STRING "null" ({@code asText()} of a null node), so openai-b's credential never resolved, the gateway filtered it
     * out, and both groups ran on one deployment.
     */
    static Map<String, Object> secondDeploymentBody(JsonNode a, String base) {
        Map<String, Object> b = new java.util.LinkedHashMap<>();
        b.put("name", "openai-b");
        b.put("adapter_type", "openai_compatible");
        b.put("base_url", base);
        b.put("credential_ref", "env:OPENAI_API_KEY");
        b.put("quirks", a.hasNonNull("quirks") ? JSON.convertValue(a.path("quirks"), Map.class) : null);
        b.put("extra_headers", a.hasNonNull("extra_headers") ? JSON.convertValue(a.path("extra_headers"), Map.class) : null);
        if (a.hasNonNull("timeout_ms")) b.put("timeout_ms", a.path("timeout_ms").asInt());
        b.put("enabled", true);
        return b;
    }

    static void postJsonTolerating409(String url, String auth, Map<String, ?> body, int expected) throws Exception {
        try {
            postJson(url, auth, body, expected);
        } catch (IllegalStateException e) {
            if (!e.getMessage().contains("409")) throw e;
            log("already present (409), continuing: " + url);
        }
    }

    static JsonNode postJson(String url, String auth, Map<String, ?> body, int expected) throws Exception {
        HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Authorization", auth)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != expected) {
            throw new IllegalStateException("POST " + url + " → " + res.statusCode() + ": " + res.body());
        }
        return JSON.readTree(res.body());
    }

    static String env(String key, String def) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? def : v;
    }

    static String mb(long bytes) { return "%.1fMB".formatted(bytes / 1048576.0); }

    /** Run-unique, so outcomes from two runs sharing an evidence directory can never be confused for each other. */
    static final String RUN_ID = env("SOAK_RUN_ID", Long.toString(System.currentTimeMillis() / 1000, 36));

    /**
     * The join key: run, cohort, replica and sequence. RequestCorrelationFilter accepts an inbound X-Request-ID
     * within [A-Za-z0-9._-]{1,128} and SILENTLY REGENERATES anything outside it, which would replace the key with
     * a random UUID and leave client_request_id holding an id the harness never recorded.
     */
    /** The response's gateway identity for the outcome row (capture v2): a UUID, "" when absent, "invalid" otherwise. */
    static String gatewayRequestId(java.net.http.HttpHeaders headers) {
        if (headers == null) return "";
        var value = headers.firstValue("X-Pointsman-Request-ID");
        if (value.isEmpty()) return "";
        try {
            java.util.UUID id = java.util.UUID.fromString(value.get().trim());
            return id.toString().equals(value.get().trim().toLowerCase(java.util.Locale.ROOT)) ? id.toString() : "invalid";
        } catch (IllegalArgumentException e) {
            return "invalid";
        }
    }

    static String clientRequestId(String cohort, String replica, long n) {
        return "lts-%s-%s-%s-%d".formatted(RUN_ID, cohort, replica, n);
    }

    /**
     * BOUNDED, INCREMENTAL CLIENT-OUTCOME RETENTION.
     *
     * <p>A four-hour soak at 200 rps is 2.88 million requests. Holding that many outcome rows in memory to write
     * at the end has two failure modes and both have already happened in this project's history: the run dies and
     * takes the only client-side evidence with it, or the rows survive and the heap they occupied is misread as a
     * leak. So rows are written as they complete and never accumulated.
     *
     * <p><b>Flush policy.</b> Buffered, flushed every {@code SOAK_OUTCOME_FLUSH_EVERY} records (default 1000) and
     * on close, with a shutdown hook so an abnormal exit still leaves everything up to the last flush. At 200 rps
     * that bounds the loss window to about five seconds of outcomes, and the loss is visible as a row count below
     * the requests made rather than as silence.
     *
     * <p><b>A writer failure is a qualification failure.</b> {@link #problem()} feeds the soak verdict: a run whose
     * client side was not retained has traffic evidence and no correlation evidence, and must not read as though
     * it had both.
     */
    static final class OutcomeLog {
        /** Capture contract v1: every run before 28 September 2026 (follow-up 2). Consumers read columns by NAME. */
        static final String HEADER_V1 = "client_request_id,cohort,phase,replica,started_at_ms,latency_ms,"
                + "http_status,error_code,id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars,scheduled_at_ms,scheduled_elapsed_ns,started_elapsed_ns";
        /** Capture contract v2: v1 plus a TRAILING {@code gateway_request_id} - the response's X-Pointsman-Request-ID,
         *  the gateway-minted UUID its ledger, dispatch and reservation rows carry. Empty when no response headers
         *  arrived (a disconnect, a timeout, a client abort): that attempt is unjoinable, never given a synthetic id;
         *  {@code invalid} when a header arrived that is not a UUID. Appended, so no existing column moves. */
        static final String HEADER = HEADER_V1 + ",gateway_request_id";
        static final int FLUSH_EVERY = Integer.parseInt(env("SOAK_OUTCOME_FLUSH_EVERY", "1000"));
        static final boolean ENABLED = !env("SOAK_CLIENT_OUTCOMES", "on").equals("off");

        private static final Object LOCK = new Object();
        private static java.io.BufferedWriter writer;
        private static long written;
        private static String problem;

        static void open() {
            if (!ENABLED) {
                log("client outcome retention is OFF (SOAK_CLIENT_OUTCOMES=off): this run cannot be reconciled");
                return;
            }
            openAt(java.nio.file.Path.of(env("EVIDENCE", "out"), "client-outcomes.csv"));
            Runtime.getRuntime().addShutdownHook(new Thread(OutcomeLog::close));
        }

        /** The opener itself, taking its target, so a test drives this code rather than a copy of it. */
        static void openAt(java.nio.file.Path out) {
            synchronized (LOCK) {
                if (writer != null) return;
                try {
                    if (out.getParent() != null) java.nio.file.Files.createDirectories(out.getParent());
                    writer = java.nio.file.Files.newBufferedWriter(out);
                    writer.write(HEADER);
                    writer.newLine();
                    writer.flush();
                    log("client outcomes -> %s (flush every %d)".formatted(out, FLUSH_EVERY));
                } catch (Exception e) {
                    problem = "client outcomes could not be opened: " + e;
                    log("CLIENT OUTCOME RETENTION FAILED: " + e);
                }
            }
        }

        static void record(String line) {
            if (!ENABLED) return;
            synchronized (LOCK) {
                if (writer == null) return;
                try {
                    writer.write(line);
                    writer.newLine();
                    if (++written % FLUSH_EVERY == 0) writer.flush();
                } catch (Exception e) {
                    if (problem == null) {
                        problem = "client outcome writing failed after " + written + " rows: " + e;
                        log("CLIENT OUTCOME RETENTION FAILED: " + e);
                    }
                }
            }
        }

        static void close() {
            synchronized (LOCK) {
                if (writer == null) return;
                try {
                    writer.flush();
                    writer.close();
                } catch (Exception e) {
                    if (problem == null) problem = "client outcomes could not be closed: " + e;
                } finally {
                    writer = null;
                }
            }
        }

        static long written() { synchronized (LOCK) { return written; } }

        /** Why the client side of the correlation cannot be trusted, or null when it can. */
        static String problem() {
            synchronized (LOCK) {
                if (!ENABLED) return "client outcome retention was disabled, so nothing can be reconciled";
                if (problem != null) return problem;
                if (writer == null && written == 0) return "client outcomes were never opened";
                return null;
            }
        }

        static void resetForTest() {
            synchronized (LOCK) { writer = null; written = 0; problem = null; }
        }
    }

    static void log(String msg) { System.out.println("[soak " + Instant.now() + "] " + msg); }

    private SoakScenario() { }
}
