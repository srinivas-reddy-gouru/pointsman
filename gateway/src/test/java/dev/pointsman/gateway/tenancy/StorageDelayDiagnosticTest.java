package dev.pointsman.gateway.tenancy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.management.HotSpotDiagnosticMXBean;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadMXBean;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * STORAGE-DELAY DIAGNOSTIC (post-r3 work package A, 4 Nov 2026). Not a qualification and not a gate: it reproduces
 * how the usage journal's bounded I/O ({@link JournalIoLimiter}) turns slow or paused storage into new-identity
 * admission refusals ({@code 503 accounting_unavailable}), with the r3 workload's arrival rate and cohort mix driving
 * the REAL journal (real files, real fsyncs, real replay) through the same unit sequence a request performs.
 *
 * <p><b>What decides the exit status.</b> Only invariants: the harness did what it planned (every planned arrival
 * issued on its open-loop schedule and given exactly one outcome, intake bound held, fault applied and released by the
 * schedule, workers and sampler terminated), the real journal ended clean, and the mocked repositories received what
 * the journal must hand over. Journal refusals and intake sheds are MEASURED OUTCOMES of the fault, reported per run
 * and never asserted: refusal classification is separate from availability.
 *
 * <p><b>Three kinds of evidence, kept apart in every run file.</b> {@code checks.plan} (the harness itself);
 * {@code checks.journal} (the real journal on the run's filesystem); {@code checks.mocked_delivery} (Mockito
 * repositories: what the journal's replay HANDS OVER, not what a database commits). Everything else - PostgreSQL
 * settlement, budgets, the HTTP mapping, the real intake filter, AD7 group rows - is listed under
 * {@code not_covered} and is untested here.
 *
 * <p><b>The simulated device.</b> Every force on the request, replay and epoch paths has a test gate in front of it
 * (the record's {@code flushGate}; {@code beforeDirectoryForce} for unit and delete directory forces;
 * {@code beforeRootFsync}/{@code beforeRmdir} for epoch creation and removal). The device hooks all of them, so a
 * "latency" fault adds L ms to EVERY force and a "pause" fault blocks every force until release. A pause also carries
 * a safety cap ({@value #PAUSE_CAP_GRACE_S} s after its scheduled end) so a missed release cannot hold workers
 * forever; a cap release fails the run. Move/quarantine/archive forces are not gated; the r3 mix never reaches them.
 *
 * <p><b>Intake.</b> The product's {@code IntakeBackpressureFilter} rule is applied at arrival: {@code tryAcquire} on
 * {@code diag.intakeMaxInFlight} (256) permits held for the request's whole life, an immediate shed when none is free.
 * The driver never blocks on capacity, so arrivals stay open-loop; a shed is recorded as {@code INTAKE_SHED}, never
 * as a journal refusal.
 *
 * <p><b>Per request</b> (cohort by the load generator's {@code (n * 37) mod 100} slot walk over the r3 mix):
 * a dispatched cohort runs {@code beginRequestAndDispatch} (its ONLY admission point), holds for its provider time,
 * then {@code settleDispatch}, {@code append} of its row (replacing the request intent) and {@code delivered} (S2);
 * replay later retires the {@code .dispatch.json}. A cache hit runs {@code beginRequest} (secureRequestIdentity, its
 * admission point), {@code append} and {@code delivered}. Cancelled cohorts keep their base cohort's journal units.
 *
 * <p><b>Evidence before cleanup.</b> Each run's JSON is written before its journal directory is touched. A run that
 * passes has its journal deleted; a run that fails keeps it (in place when the journal base is the evidence
 * directory, otherwise copied into {@code retained-journals/} with a verified SHA-256 manifest, the original left for
 * the launcher). {@code summary.json} is rewritten after every run and {@code diagnostic-result.json} at the end,
 * before the final assertion.
 *
 * <p>Usage: {@code ./mvnw -o test -Pmeasurement -Dtest=StorageDelayDiagnosticTest -Ddiag.scenarios=baseline,pause:5
 * -Ddiag.reps=3 -Ddiag.out=<dir> -Ddiag.journalBase=<dir>}. Other knobs: {@code diag.rps} (50),
 * {@code diag.concurrency} (16), {@code diag.admissionWaiting} (32, the v1 profile), {@code diag.intakeMaxInFlight}
 * (256), {@code diag.warmSec} (10), {@code diag.faultSec} (latency window, 10), {@code diag.recoverSec} (20),
 * {@code diag.maxArrivalLagMs} (100), {@code diag.workerShutdownSec} (120), {@code diag.drainSec} (60),
 * {@code diag.seed}, {@code diag.arm} and {@code diag.source} (both recorded verbatim).
 */
@Tag("measurement")
class StorageDelayDiagnosticTest {

    /** The r3 mix (sealed soak.log): code, share %, provider hold p99 ms (sealed client p99), dispatched? */
    private enum Cohort {
        SYN("syn", 25, 684, true), HIT("hit", 15, 0, false), SSE("sse", 10, 291, true), SSL("ssl", 5, 6651, true),
        SSC("ssc", 5, 184, true), SYC("syc", 5, 684, true), BIG("big", 5, 736, true), GBL("gbl", 10, 688, true),
        GCO("gco", 10, 685, true), SGB("sgb", 5, 299, true), SGC("sgc", 5, 298, true);
        final String code; final int share; final int holdP99Ms; final boolean dispatched;
        Cohort(String code, int share, int holdP99Ms, boolean dispatched) {
            this.code = code; this.share = share; this.holdP99Ms = holdP99Ms; this.dispatched = dispatched;
        }
        /** The load generator's deterministic interleave: request n takes slot (n * 37) mod 100. */
        static Cohort forRequest(long n) {
            int slot = (int) ((n * 37) % 100), at = 0;
            for (Cohort c : values()) { at += c.share; if (slot < at) return c; }
            throw new IllegalStateException("shares do not cover slot " + slot);
        }
    }

    /** A volume whose every force can be slowed by a fixed latency or blocked until released (or its safety cap). */
    static final class SimulatedDevice {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition released = lock.newCondition();
        private volatile boolean paused;
        private volatile long pauseCapNanos;
        private volatile long latencyNanos;
        final LongAdder forces = new LongAdder();
        final LongAdder capReleases = new LongAdder();
        final AtomicInteger blockedNow = new AtomicInteger();

        void force() {
            forces.increment();
            if (paused) {
                blockedNow.incrementAndGet();
                lock.lock();
                try {
                    while (paused) {
                        long left = pauseCapNanos - System.nanoTime();
                        if (left <= 0) { capReleases.increment(); break; }
                        try {
                            released.awaitNanos(left);
                        } catch (InterruptedException ignored) {
                            // Deliberately not restored: the journal's next FileChannel.force would turn it into a
                            // ClosedByInterruptException, which no storage stall produces. This harness never interrupts.
                        }
                    }
                } finally {
                    lock.unlock();
                    blockedNow.decrementAndGet();
                }
            }
            long latency = latencyNanos;
            if (latency > 0) {
                long until = System.nanoTime() + latency;
                for (long left = latency; left > 0; left = until - System.nanoTime()) LockSupport.parkNanos(left);
            }
        }
        void latency(long millis) { latencyNanos = TimeUnit.MILLISECONDS.toNanos(millis); }
        void pause(long capAtNanos) { pauseCapNanos = capAtNanos; paused = true; }
        /** Idempotent: no latency, no pause, every blocked force woken. */
        void clear() {
            latencyNanos = 0;
            lock.lock();
            try { paused = false; released.signalAll(); } finally { lock.unlock(); }
        }
    }

    record Scenario(String name, String kind, double value) {
        static Scenario parse(String spec) {
            String s = spec.trim();
            if (s.equals("baseline")) return new Scenario(s, "baseline", 0);
            int colon = s.indexOf(':');
            if (colon < 0) throw new IllegalArgumentException("scenario '" + s + "' is not baseline, lat:<ms> or pause:<s>");
            String kind = s.substring(0, colon);
            if (!kind.equals("lat") && !kind.equals("pause")) throw new IllegalArgumentException("unknown scenario kind " + kind);
            double value = Double.parseDouble(s.substring(colon + 1));
            if (!(value > 0) || Double.isInfinite(value)) throw new IllegalArgumentException("scenario '" + s + "' needs a positive value");
            return new Scenario(s, kind, value);
        }
    }

    record Outcome(long n, Cohort cohort, UUID requestId, long scheduledNs, long startedNs, long admittedNs, long endNs,
                   String result, String reason) { }

    record RunResult(Map<String, Object> summary, boolean pass, List<String> failedChecks, List<String> errors,
                     boolean abortRemaining) { }

    private static final String SERVED = "SERVED", REFUSED = "REFUSED", INTAKE_SHED = "INTAKE_SHED";
    private static final long PAUSE_CAP_GRACE_S = 60;
    private static final Set<String> FORCE_POINTS = Set.of("beforeDirectoryForce", "beforeRootFsync", "beforeRmdir");
    private static final Set<String> REFUSAL_REASONS =
            Set.of("capacity", "io_saturated", "admission_wait_timeout", "admission_wait_full", "admission_cancelled", "admission_closed", "ring_exhausted", "epoch_create_timeout", "epoch_create_failed");
    private static final List<String> NOT_COVERED = List.of(
            "PostgreSQL: the S1 delivery transaction (usage row, charges, SETTLED) is not run; delivered() is called as if it committed",
            "repositories are Mockito mocks: delivery checks prove what the journal HANDS OVER, not what a database commits or rejects",
            "budget counters, Redis, the spend ledger and the r3 AD7 group-row reconciliation",
            "the controller/exception-handler mapping of a refusal to HTTP 503 accounting_unavailable and its failure-row policy",
            "the real IntakeBackpressureFilter (its rule is simulated at arrival) and per-key concurrency, rate limits, guardrails, routing",
            "provider calls and cache lookups (provider time is a sleep; a cache hit does no lookup)",
            "journal crash/restart recovery",
            "what caused the r3 guest storage delay");

    private static final OperatingSystemMXBean OS = ManagementFactory.getOperatingSystemMXBean();
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();

    private static String prop(String key, String fallback) { return System.getProperty(key, fallback); }
    private static int intProp(String key, int fallback) { return Integer.parseInt(prop(key, String.valueOf(fallback))); }

    @Test
    void diagnose() throws Exception {
        List<Scenario> scenarios = Arrays.stream(prop("diag.scenarios", "baseline,lat:20,lat:40,lat:80,pause:1,pause:5,pause:30")
                .split(",")).map(Scenario::parse).toList();
        int reps = intProp("diag.reps", 3);
        Path out = Path.of(prop("diag.out", "target/storage-delay-diagnostic")).toAbsolutePath().normalize();
        Path journalBase = Path.of(prop("diag.journalBase", out.toString())).toAbsolutePath().normalize();
        Files.createDirectories(out);
        Files.createDirectories(journalBase);
        ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

        List<Map<String, Object>> summary = new ArrayList<>();
        List<String> failures = new ArrayList<>(), notRun = new ArrayList<>();
        String abortedAfter = null;
        for (Scenario scenario : scenarios) {
            for (int rep = 1; rep <= reps; rep++) {
                String runName = scenario.name().replace(':', '-') + "-r" + rep;
                if (abortedAfter != null) { notRun.add(runName); continue; }
                DiagnosticRun run = new DiagnosticRun(scenario, rep, runName, out, journalBase);
                run.execute();
                RunResult r = run.finish(json);
                summary.add(r.summary());
                json.writeValue(out.resolve("summary.json").toFile(), summary);
                if (!r.pass()) failures.add(runName + " failed " + r.failedChecks() + (r.errors().isEmpty() ? "" : " errors " + r.errors().size()));
                if (r.abortRemaining()) abortedAfter = runName;
                System.out.println("[storage-delay] " + r.summary());
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", "DIAGNOSTIC - not qualification");
        result.put("arm", prop("diag.arm", "unspecified"));
        result.put("source", prop("diag.source", "unrecorded"));
        result.put("scenarios", scenarios.stream().map(Scenario::name).toList());
        result.put("reps", reps);
        result.put("runs_completed", summary.size());
        result.put("invariants_pass", failures.isEmpty() && notRun.isEmpty());
        result.put("failed_runs", failures);
        result.put("not_run", notRun);
        result.put("aborted_after", abortedAfter);
        result.put("availability", "MEASURED, NOT ASSERTED: journal refusals and intake sheds are outcomes of the fault, "
                + "reported per run; only invariants decide the exit status");
        result.put("not_covered", NOT_COVERED);
        json.writeValue(out.resolve("diagnostic-result.json").toFile(), result);

        assertTrue(failures.isEmpty() && notRun.isEmpty(), () -> "storage-delay diagnostic invariants failed: " + failures
                + (notRun.isEmpty() ? "" : "; not run after an abort: " + notRun) + " (see " + out + ")");
    }

    /** One scenario repetition: its own journal, device, intake and evidence. */
    private static final class DiagnosticRun {
        final Scenario scenario; final int rep; final String name; final Path out; final Path journalBase;
        final int rps = intProp("diag.rps", 50), k = intProp("diag.concurrency", 16), q = intProp("diag.admissionWaiting", 32);
        final int intakeMax = intProp("diag.intakeMaxInFlight", 256);
        final int admissionWaitMs = intProp("diag.admissionWaitMs", 0), admissionMaxWaiters = intProp("diag.admissionMaxWaiters", 64);
        final int warmSec = intProp("diag.warmSec", 10), recoverSec = intProp("diag.recoverSec", 20);
        final long maxLagMs = intProp("diag.maxArrivalLagMs", 100);
        final int workerShutdownSec = intProp("diag.workerShutdownSec", 120), drainSec = intProp("diag.drainSec", 60);
        final double faultSec;
        final long seed, tickNs, total;
        final long[] lagNs;
        final Semaphore intake;

        final SimulatedDevice device = new SimulatedDevice();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final UsageEventRepository usage = mock(UsageEventRepository.class);
        final ProviderDispatchRepository dispatches = mock(ProviderDispatchRepository.class);
        final ConcurrentHashMap<UUID, AtomicInteger> usageHandovers = new ConcurrentHashMap<>();
        final ConcurrentHashMap<UUID, AtomicInteger> dispatchHandovers = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<Outcome> outcomes = new ConcurrentLinkedQueue<>();
        final AtomicInteger maxInFlight = new AtomicInteger();
        final List<Map<String, Object>> series = Collections.synchronizedList(new ArrayList<>());
        final LongAdder samplerErrors = new LongAdder();
        final Map<String, Object> marks = Collections.synchronizedMap(new LinkedHashMap<>());
        final List<String> errors = Collections.synchronizedList(new ArrayList<>());

        Path root;
        UsageJournal journal;
        JournalIoLimiter io;
        ScheduledExecutorService sampler;
        ExecutorService requests;
        volatile long t0;
        long issued;
        boolean faultOn, faultOff, workersTerminated, samplerTerminated, drained, journalClosed;

        DiagnosticRun(Scenario scenario, int rep, String name, Path out, Path journalBase) {
            this.scenario = scenario; this.rep = rep; this.name = name; this.out = out; this.journalBase = journalBase;
            this.faultSec = scenario.kind().equals("pause") ? scenario.value() : intProp("diag.faultSec", 10);
            this.seed = Long.parseLong(prop("diag.seed", "20261104")) + rep;
            this.tickNs = TimeUnit.SECONDS.toNanos(1) / rps;
            this.total = (long) Math.ceil(warmSec + faultSec + recoverSec) * rps;
            this.lagNs = new long[(int) total];
            Arrays.fill(lagNs, -1);
            this.intake = new Semaphore(intakeMax);
            when(usage.saveAndFlush(any())).thenAnswer(a -> {
                UsageEvent e = a.getArgument(0);
                usageHandovers.computeIfAbsent(e.getEventId(), x -> new AtomicInteger()).incrementAndGet();
                return e;
            });
            when(dispatches.saveAndFlush(any())).thenAnswer(a -> {
                ProviderDispatch d = a.getArgument(0);
                dispatchHandovers.computeIfAbsent(d.getRequestId(), x -> new AtomicInteger()).incrementAndGet();
                return d;
            });
        }

        private long sinceT0(long nanos) { return TimeUnit.NANOSECONDS.toMillis(nanos - t0); }

        void execute() {
            try {
                root = Files.createTempDirectory(journalBase, "journal-" + name + "-");
                journal = new UsageJournal(usage, meters, root.toString(), 10_000, 100, 1000,
                        new JournalEpochStore.Options(1024, 32, 60_000, 250, 268435456, 10, k, q, admissionWaitMs, admissionMaxWaiters));
                journal.setDispatchRepository(dispatches);
                journal.flushGate(base -> device.force());
                journal.epochGate((point, path) -> { if (FORCE_POINTS.contains(point)) device.force(); });
                journal.startReplay();
                io = journal.ioLimiter();
                drive();
            } catch (Throwable t) {
                errors.add("run: " + stack(t));
            } finally {
                endFault("finally");
            }
            awaitWorkers();
            drain();
            stopSampler();
        }

        private void drive() {
            IdentityBundle bundle = TestBundles.expiringAt(null);
            Random random = new Random(seed);
            long[] holdMs = new long[(int) total];
            for (int i = 0; i < total; i++) {
                Cohort c = Cohort.forRequest(i);
                holdMs[i] = c.holdP99Ms == 0 ? 0 : c.holdP99Ms / 2 + random.nextInt(c.holdP99Ms / 2 + 1);
            }
            t0 = System.nanoTime();
            marks.put("t0_wall", Instant.now().toString());
            long faultStartNs = t0 + TimeUnit.SECONDS.toNanos(warmSec);
            long faultEndNs = faultStartNs + (long) (faultSec * 1e9);
            sampler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "storage-delay-sampler");
                t.setDaemon(true);
                return t;
            });
            sampler.scheduleAtFixedRate(this::sample, 0, 100, TimeUnit.MILLISECONDS);
            requests = Executors.newVirtualThreadPerTaskExecutor();
            for (long n = 0; n < total; n++) {
                long scheduled = t0 + n * tickNs;
                for (long left = scheduled - System.nanoTime(); left > 0; left = scheduled - System.nanoTime()) LockSupport.parkNanos(left);
                long now = System.nanoTime();
                lagNs[(int) n] = now - scheduled;
                if (!faultOn && now >= faultStartNs && !scenario.kind().equals("baseline")) {
                    faultOn = true;
                    if (scenario.kind().equals("pause")) device.pause(faultEndNs + TimeUnit.SECONDS.toNanos(PAUSE_CAP_GRACE_S));
                    else device.latency((long) scenario.value());
                    marks.put("fault_trigger_ms", sinceT0(System.nanoTime()));
                }
                if (faultOn && !faultOff && now >= faultEndNs) endFault("schedule");
                issued++;
                Cohort cohort = Cohort.forRequest(n);
                if (!intake.tryAcquire()) {
                    long at = System.nanoTime();
                    outcomes.add(new Outcome(n, cohort, null, scheduled, at, -1, at, INTAKE_SHED, "overloaded"));
                    continue;
                }
                maxInFlight.accumulateAndGet(intakeMax - intake.availablePermits(), Math::max);
                final long id = n;
                final long hold = holdMs[(int) n];
                try {
                    requests.submit(() -> {
                        try { serve(journal, bundle, id, scheduled, hold, outcomes); } finally { intake.release(); }
                    });
                } catch (Throwable t) {
                    intake.release();
                    long at = System.nanoTime();
                    outcomes.add(new Outcome(n, cohort, null, scheduled, at, -1, at, "FAILED:submit", t.toString()));
                }
            }
            if (faultOn && !faultOff) endFault("schedule");
            marks.put("arrivals_end_ms", sinceT0(System.nanoTime()));
        }

        private void endFault(String by) {
            device.clear();
            if (faultOn && !faultOff) {
                faultOff = true;
                marks.put("fault_release_ms", sinceT0(System.nanoTime()));
                marks.put("fault_released_by", by);
            }
        }

        private void awaitWorkers() {
            if (requests == null) { workersTerminated = true; return; }
            requests.shutdown();
            try {
                workersTerminated = requests.awaitTermination(workerShutdownSec, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errors.add("interrupted while awaiting request workers");
            }
            marks.put("requests_done_ms", sinceT0(System.nanoTime()));
            if (!workersTerminated) {
                errors.add("request workers still running " + workerShutdownSec + " s after the last arrival "
                        + "(not interrupted; journal retained; remaining runs aborted)");
                marks.put("thread_dump", dumpThreads(out.resolve(name + "-threads.json")));
            }
        }

        private void drain() {
            if (journal == null || io == null || !workersTerminated) return;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(drainSec);
            try {
                while (busy() && System.nanoTime() < deadline) Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errors.add("interrupted while draining the journal");
            }
            drained = !busy();
            marks.put("journal_drained_ms", sinceT0(System.nanoTime()));
        }

        private boolean busy() { return journal.pending() > 0 || io.active() > 0 || io.queued() > 0; }

        private void stopSampler() {
            if (sampler == null) { samplerTerminated = true; return; }
            sampler.shutdown();
            try {
                samplerTerminated = sampler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errors.add("interrupted while stopping the sampler");
            }
        }

        private void sample() {
            try {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("t_ms", sinceT0(System.nanoTime()));
                s.put("active", io.active()); s.put("queued", io.queued()); s.put("available", io.available());
                s.put("admission_waiters", io.admissionWaiters());
                s.put("in_flight", intakeMax - intake.availablePermits());
                s.put("device_blocked", device.blockedNow.get());
                s.put("pending_records", journal.pending());
                s.put("refused_total", count(meters, "gateway.usage.journal.admission_refused"));
                s.put("platform_threads", THREADS.getThreadCount());
                s.put("heap_used", MEMORY.getHeapMemoryUsage().getUsed());
                if (OS instanceof com.sun.management.UnixOperatingSystemMXBean unix) s.put("open_fds", unix.getOpenFileDescriptorCount());
                series.add(s);
            } catch (Throwable t) {
                samplerErrors.increment();
            }
        }

        /** Checks, then close, then retention, then the run's evidence file, and only then cleanup of a passing journal. */
        RunResult finish(ObjectMapper json) throws IOException {
            List<Outcome> all = new ArrayList<>(outcomes);
            Map<String, Object> plan = planChecks(all);
            Map<String, Object> journalChecks = journalChecks(all);
            Map<String, Object> delivery = deliveryChecks(all);

            if (journal != null) {
                try { journal.close(); journalClosed = true; }
                catch (Throwable t) { errors.add("journal close: " + stack(t)); }
            }
            assertion(journalChecks, "journal_closed", journal != null && journalClosed);

            List<String> failed = new ArrayList<>();
            collectFailed("plan", plan, failed);
            collectFailed("journal", journalChecks, failed);
            collectFailed("mocked_delivery", delivery, failed);
            boolean pass = failed.isEmpty() && errors.isEmpty();

            Map<String, Object> retained = null;
            if (!pass && root != null) {
                try {
                    retained = retain();
                } catch (Throwable t) {
                    errors.add("retention: " + stack(t));
                    retained = new LinkedHashMap<>(Map.of("error", t.toString(), "original_kept", root.toString()));
                }
            }

            Map<String, Object> summary = summarize(all, pass, failed);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("kind", "DIAGNOSTIC - not qualification");
            result.put("run", name);
            result.put("config", config());
            result.put("marks", new LinkedHashMap<>(marks));
            Map<String, Object> verdict = new LinkedHashMap<>();
            verdict.put("invariants_pass", pass);
            verdict.put("failed_checks", failed);
            verdict.put("errors", new ArrayList<>(errors));
            verdict.put("availability", "measured, not asserted");
            result.put("verdict", verdict);
            result.put("summary", summary);
            Map<String, Object> checks = new LinkedHashMap<>();
            checks.put("plan", plan);
            checks.put("journal", journalChecks);
            checks.put("mocked_delivery", delivery);
            result.put("checks", checks);
            result.put("not_covered", NOT_COVERED);
            result.put("retained_journal", retained);
            result.put("journal_timers", timers(meters));
            result.put("series_100ms", new ArrayList<>(series));
            result.put("request_outcomes", all.stream().map(o -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("arrival", o.n()); row.put("cohort", o.cohort().code); row.put("request_id", o.requestId());
                row.put("scheduled_ms", sinceT0(o.scheduledNs())); row.put("started_ms", sinceT0(o.startedNs()));
                row.put("admitted_ms", o.admittedNs() < 0 ? null : sinceT0(o.admittedNs()));
                row.put("ended_ms", sinceT0(o.endNs())); row.put("result", o.result()); row.put("reason", o.reason());
                row.put("latency_ms", TimeUnit.NANOSECONDS.toMillis(o.endNs() - o.scheduledNs()));
                return row;
            }).toList());
            json.writeValue(out.resolve(name + ".json").toFile(), result);

            if (pass && root != null) {
                try {
                    deleteTree(root);
                } catch (IOException e) {
                    Files.writeString(out.resolve("cleanup-errors.txt"), name + ": " + e + System.lineSeparator(),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
            }
            boolean abort = !workersTerminated || (journal != null && !journalClosed);
            return new RunResult(summary, pass, failed, new ArrayList<>(errors), abort);
        }

        private Map<String, Object> planChecks(List<Outcome> all) {
            Map<String, Object> g = group("HARNESS PLAN: the run did what it planned - open-loop arrivals on schedule, the "
                    + "intake bound held, every planned arrival given exactly one outcome, the fault applied and released by the schedule.");
            Set<Long> distinct = new HashSet<>();
            boolean inRange = true;
            for (Outcome o : all) { distinct.add(o.n()); if (o.n() < 0 || o.n() >= total) inRange = false; }
            Map<String, Long> byResult = new TreeMap<>();
            all.forEach(o -> byResult.merge(o.result().startsWith("FAILED") ? "FAILED" : o.result(), 1L, Long::sum));
            value(g, "planned_arrivals", total);
            value(g, "arrivals_issued", issued);
            value(g, "outcomes_recorded", all.size());
            value(g, "outcomes_by_result", byResult);
            assertion(g, "every_planned_arrival_issued", issued == total);
            assertion(g, "exactly_one_outcome_per_planned_arrival", all.size() == total && distinct.size() == total && inRange);
            assertion(g, "outcomes_partition_the_arrivals", byResult.values().stream().mapToLong(Long::longValue).sum() == total);
            long[] lags = Arrays.stream(lagNs).filter(x -> x >= 0).sorted().toArray();
            value(g, "arrival_lag_ms_p50_p99_max", pct(Arrays.stream(lags).map(TimeUnit.NANOSECONDS::toMillis).toArray()));
            value(g, "max_arrival_lag_ms_allowed", maxLagMs);
            assertion(g, "open_loop_arrivals_on_schedule", lags.length == total && lags.length > 0
                    && TimeUnit.NANOSECONDS.toMillis(lags[lags.length - 1]) <= maxLagMs);
            value(g, "max_in_flight", maxInFlight.get());
            value(g, "intake_max_in_flight", intakeMax);
            assertion(g, "intake_bound_held", maxInFlight.get() <= intakeMax);
            assertion(g, "admission_waiter_bound_held", series.stream().allMatch(m -> (Integer)m.get("admission_waiters") <= admissionMaxWaiters));
            assertion(g, "intake_permits_all_returned", intake.availablePermits() == intakeMax);
            assertion(g, "request_workers_terminated", workersTerminated);
            assertion(g, "sampler_terminated", samplerTerminated);
            value(g, "sampler_errors", samplerErrors.sum());
            value(g, "samples", series.size());
            assertion(g, "sampler_ok", samplerErrors.sum() == 0 && !series.isEmpty());
            boolean baseline = scenario.kind().equals("baseline");
            assertion(g, "fault_applied_and_released_by_schedule", baseline
                    ? !marks.containsKey("fault_trigger_ms")
                    : marks.containsKey("fault_trigger_ms") && "schedule".equals(marks.get("fault_released_by")));
            value(g, "device_forces", device.forces.sum());
            value(g, "device_safety_cap_releases", device.capReleases.sum());
            assertion(g, "pause_released_by_driver_not_safety_cap", device.capReleases.sum() == 0);
            return g;
        }

        private Map<String, Object> journalChecks(List<Outcome> all) {
            Map<String, Object> g = group("REAL JOURNAL (UsageJournal, JournalEpochStore, JournalIoLimiter; real files and "
                    + "fsyncs on this run's filesystem): state after the drain, and how every non-served request ended.");
            assertion(g, "journal_constructed", journal != null && io != null);
            if (journal != null && io != null) {
                value(g, "limiter_active", io.active());
                value(g, "limiter_queued", io.queued());
                value(g, "limiter_available", io.available());
                assertion(g, "limiter_idle", io.active() == 0 && io.queued() == 0 && io.available() == k && io.admissionWaiters() == 0);
                value(g, "pending_records", journal.pending());
                assertion(g, "no_pending_records", journal.pending() == 0);
                value(g, "pending_identities", journal.pendingIdentities().size());
                assertion(g, "no_pending_identities", journal.pendingIdentities().isEmpty());
            }
            assertion(g, "drained_within_bound", drained);
            long leftover = -1;
            if (root != null) {
                try (var files = Files.walk(root)) {
                    leftover = files.filter(Files::isRegularFile).map(p -> p.getFileName().toString())
                            .filter(JournalEpochStore::isRecord).count();
                } catch (IOException e) {
                    errors.add("record walk: " + e);
                }
            }
            value(g, "record_files_left", leftover);
            assertion(g, "no_record_files_left", leftover == 0);
            Map<String, Long> failedBy = new TreeMap<>();
            all.stream().filter(o -> o.result().startsWith("FAILED")).forEach(o -> failedBy.merge(o.result(), 1L, Long::sum));
            value(g, "failed_by_step", failedBy);
            assertion(g, "no_failed_requests", failedBy.isEmpty());
            List<Outcome> refused = all.stream().filter(o -> o.result().equals(REFUSED)).toList();
            Map<String, Long> reasons = new TreeMap<>();
            refused.forEach(o -> reasons.merge(String.valueOf(o.reason()), 1L, Long::sum));
            value(g, "refusals_by_reason", reasons);
            assertion(g, "every_refusal_a_typed_admission_refusal", refused.stream().allMatch(o -> o.reason() != null && REFUSAL_REASONS.contains(o.reason())));
            assertion(g, "every_refusal_before_provider_work", refused.stream().allMatch(o -> o.admittedNs() < 0));
            return g;
        }

        private Map<String, Object> deliveryChecks(List<Outcome> all) {
            Map<String, Object> g = group("MOCKED DELIVERY (Mockito repositories): what the journal's replay HANDS OVER to the "
                    + "repository interface. Nothing is committed, no constraint or transaction runs, and existsBy* always "
                    + "answers false, so every hand-over is counted. This is not end-to-end accounting.");
            Set<UUID> servedDispatched = all.stream().filter(o -> o.result().equals(SERVED) && o.cohort().dispatched)
                    .map(Outcome::requestId).collect(Collectors.toSet());
            Set<UUID> refusedIds = all.stream().filter(o -> o.result().equals(REFUSED))
                    .map(Outcome::requestId).filter(Objects::nonNull).collect(Collectors.toSet());
            Set<UUID> handed = new HashSet<>(dispatchHandovers.keySet());
            value(g, "dispatch_handovers", dispatchHandovers.values().stream().mapToInt(AtomicInteger::get).sum());
            value(g, "dispatch_requests_handed_over", handed.size());
            value(g, "served_dispatched_requests", servedDispatched.size());
            assertion(g, "no_duplicate_dispatch_handover", dispatchHandovers.values().stream().allMatch(c -> c.get() == 1));
            assertion(g, "every_served_dispatch_handed_over", handed.containsAll(servedDispatched));
            assertion(g, "no_dispatch_handover_for_unserved_request", servedDispatched.containsAll(handed));
            assertion(g, "no_handover_for_refused_request", Collections.disjoint(handed, refusedIds));
            value(g, "usage_rows_handed_over_by_replay", usageHandovers.values().stream().mapToInt(AtomicInteger::get).sum());
            assertion(g, "no_duplicate_usage_handover", usageHandovers.values().stream().allMatch(c -> c.get() == 1));
            return g;
        }

        private Map<String, Object> retain() throws IOException {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("original", root.toString());
            if (out.equals(root.getParent())) {
                r.put("mode", "kept in place (the journal base is the evidence directory)");
                r.put("path", root.toString());
                r.putAll(manifest(root, null, out.resolve(root.getFileName() + ".sha256")));
                return r;
            }
            Path dir = out.resolve("retained-journals");
            Path dest = dir.resolve(root.getFileName().toString());
            Files.createDirectories(dir);
            r.put("mode", "copied into the evidence directory and verified; the original is left for the launcher's verified removal");
            r.put("path", dest.toString());
            r.putAll(manifest(root, dest, dir.resolve(root.getFileName() + ".sha256")));
            return r;
        }

        private Map<String, Object> config() {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("scenario", scenario.name()); c.put("rep", rep); c.put("arm", prop("diag.arm", "unspecified"));
            c.put("seed", seed); c.put("rps", rps); c.put("planned_arrivals", total);
            c.put("io_concurrency_K", k); c.put("admission_waiting_Q", q); c.put("intake_max_in_flight", intakeMax);
            c.put("warm_s", warmSec); c.put("fault_s", faultSec); c.put("recover_s", recoverSec);
            c.put("max_arrival_lag_ms", maxLagMs); c.put("worker_shutdown_s", workerShutdownSec); c.put("drain_s", drainSec);
            c.put("pause_cap_grace_s", PAUSE_CAP_GRACE_S);
            c.put("admission_policy", "bounded FIFO wait before allocation; zero retains immediate refusal");
            c.put("admission_wait_ms", admissionWaitMs); c.put("admission_max_waiters", admissionMaxWaiters);
            c.put("intake_policy", "IntakeBackpressureFilter rule simulated at arrival: tryAcquire on intake_max_in_flight "
                    + "permits held for the request's whole life; immediate shed (503 overloaded) when none is free; the driver never blocks");
            c.put("source", prop("diag.source", "unrecorded"));
            c.put("journal_root", root == null ? null : root.toString());
            c.put("out", out.toString());
            c.put("java", System.getProperty("java.version"));
            c.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
            c.put("cpus", Runtime.getRuntime().availableProcessors());
            c.put("max_heap_bytes", Runtime.getRuntime().maxMemory());
            return c;
        }

        private Map<String, Object> summarize(List<Outcome> all, boolean pass, List<String> failed) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("scenario", scenario.name()); s.put("rep", rep); s.put("arm", prop("diag.arm", "unspecified"));
            s.put("planned", total);
            s.put("outcomes", all.size());
            s.put("served", all.stream().filter(o -> o.result().equals(SERVED)).count());
            window(s, "refused", all.stream().filter(o -> o.result().equals(REFUSED)).toList());
            window(s, "intake_shed", all.stream().filter(o -> o.result().equals(INTAKE_SHED)).toList());
            s.put("failed", all.stream().filter(o -> o.result().startsWith("FAILED")).count());
            long[] lat = all.stream().filter(o -> o.result().equals(SERVED)).mapToLong(o -> TimeUnit.NANOSECONDS.toMillis(o.endNs() - o.scheduledNs())).sorted().toArray();
            long[] admit = all.stream().filter(o -> o.admittedNs() > 0).mapToLong(o -> TimeUnit.NANOSECONDS.toMillis(o.admittedNs() - o.startedNs())).sorted().toArray();
            long[] refuseLat = all.stream().filter(o -> o.result().equals(REFUSED)).mapToLong(o -> TimeUnit.NANOSECONDS.toMillis(o.endNs() - o.scheduledNs())).sorted().toArray();
            s.put("served_latency_ms_p50_p99_max", pct(lat));
            Map<String, Object> byCohort = new TreeMap<>();
            all.stream().map(o -> o.cohort().code).distinct().forEach(code -> {
                List<Outcome> cohort = all.stream().filter(o -> o.cohort().code.equals(code)).toList();
                long[] servedLatencies = cohort.stream().filter(o -> o.result().equals(SERVED))
                        .mapToLong(o -> TimeUnit.NANOSECONDS.toMillis(o.endNs() - o.scheduledNs())).sorted().toArray();
                byCohort.put(code, Map.of("arrivals", cohort.size(), "served", servedLatencies.length,
                        "served_latency_ms_p50_p99_max", pct(servedLatencies)));
            });
            s.put("cohort_latency", byCohort);
            s.put("admission_ms_p50_p99_max", pct(admit));
            s.put("refusal_response_ms_p50_p99_max", pct(refuseLat));
            s.put("max_in_flight", maxInFlight.get());
            List<Map<String, Object>> samples = new ArrayList<>(series);
            s.put("max_admission_waiters", samples.stream().mapToInt(m -> (Integer) m.get("admission_waiters")).max().orElse(0));
            s.put("max_queued", samples.stream().mapToInt(m -> (Integer) m.get("queued")).max().orElse(0));
            s.put("max_open_fds", samples.stream().filter(m -> m.containsKey("open_fds")).mapToLong(m -> (Long) m.get("open_fds")).max().orElse(-1));
            s.put("max_platform_threads", samples.stream().mapToInt(m -> (Integer) m.get("platform_threads")).max().orElse(0));
            s.put("device_forces", device.forces.sum());
            Object release = marks.get("fault_release_ms"), drainedAt = marks.get("journal_drained_ms"), done = marks.get("requests_done_ms");
            s.put("fault_trigger_ms", marks.get("fault_trigger_ms"));
            s.put("fault_release_ms", release);
            if (release instanceof Long r) {
                samples.stream().filter(m -> (Long) m.get("t_ms") >= r && (Integer) m.get("queued") == 0 && (Integer) m.get("active") == 0)
                        .findFirst().ifPresent(m -> s.put("queue_recovered_ms_after_release", (Long) m.get("t_ms") - r));
            }
            s.put("journal_drained_ms_after_requests", drainedAt instanceof Long d && done instanceof Long e ? d - e : null);
            s.put("invariants_pass", pass);
            s.put("failed_checks", failed);
            return s;
        }

        private void window(Map<String, Object> s, String label, List<Outcome> list) {
            s.put(label, list.size());
            if (list.isEmpty()) return;
            List<Outcome> sorted = list.stream().sorted(Comparator.comparingLong(Outcome::startedNs)).toList();
            Map<String, Long> reasons = new TreeMap<>(), byCohort = new TreeMap<>();
            sorted.forEach(o -> { reasons.merge(String.valueOf(o.reason()), 1L, Long::sum); byCohort.merge(o.cohort().code, 1L, Long::sum); });
            s.put(label + "_by_reason", reasons);
            s.put(label + "_by_cohort", byCohort);
            long first = sorted.get(0).startedNs(), last = sorted.get(sorted.size() - 1).startedNs();
            s.put(label + "_window_ms", TimeUnit.NANOSECONDS.toMillis(last - first));
            if (marks.get("fault_trigger_ms") instanceof Long trigger) {
                s.put(label + "_first_ms_after_trigger", sinceT0(first) - trigger);
                s.put(label + "_last_ms_after_trigger", sinceT0(last) - trigger);
            }
        }
    }

    private static void serve(UsageJournal journal, IdentityBundle bundle, long n, long scheduledNs, long holdMs,
                              Queue<Outcome> outcomes) {
        long started = System.nanoTime(), admitted = -1;
        Cohort cohort = Cohort.forRequest(n);
        UUID requestId = UUID.randomUUID();
        RequestIdentity identity = new RequestIdentity(requestId, "lts-diag-" + cohort.code + "-" + n);
        String step = "admission";
        try {
            ProviderDispatch dispatch = null;
            if (cohort.dispatched) {
                dispatch = new ProviderDispatch(UUID.randomUUID(), requestId, 1, 1, 1, bundle.orgId(), bundle.appId(),
                        bundle.userId(), bundle.keyId(), "openai", "gpt-load", null, cohort.code.startsWith("s"),
                        Instant.now(), null, ProviderDispatch.Outcome.UNKNOWN, null, null, null, null, null, "UNKNOWN");
                journal.beginRequestAndDispatch(bundle, identity, "gpt-load", "openai", dispatch);
            } else {
                journal.beginRequest(bundle, identity, "gpt-load", null);
            }
            admitted = System.nanoTime();
            step = "provider";
            if (holdMs > 0) Thread.sleep(holdMs);
            if (dispatch != null) {
                step = "settleDispatch";
                journal.settleDispatch(dispatch.settled(ProviderDispatch.Outcome.OBSERVED, 200, null, 10, 20,
                        new BigDecimal("0.000123"), "OBSERVED", "gpt-load"));
            }
            step = "append";
            UsageEvent row = new UsageEvent(bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(), "gpt-load",
                    cohort.dispatched ? "openai" : null, 10, 20, 30, new BigDecimal("0.000123"), !cohort.dispatched, null,
                    200, null, holdMs, null, cohort.dispatched ? "UPSTREAM" : "CACHE", null, "OBSERVED");
            row.requestIdentity(requestId, identity.clientRequestId());
            journal.append(row);
            step = "delivered";
            journal.delivered(row.getEventId());
            outcomes.add(new Outcome(n, cohort, requestId, scheduledNs, started, admitted, System.nanoTime(), SERVED, null));
        } catch (UsageJournal.JournalUnavailableException e) {
            String reason = e.getCause() instanceof JournalEpochStore.AdmissionRefused r ? r.reason : e.getCause() == null ? "?" : e.getCause().getMessage();
            String result = e.admissionRefused() && step.equals("admission") ? REFUSED : "FAILED:" + step;
            outcomes.add(new Outcome(n, cohort, requestId, scheduledNs, started, admitted, System.nanoTime(), result, reason));
        } catch (Throwable t) {
            outcomes.add(new Outcome(n, cohort, requestId, scheduledNs, started, admitted, System.nanoTime(), "FAILED:" + step,
                    t.getClass().getSimpleName() + ": " + t.getMessage()));
        }
    }

    private static Map<String, Object> group(String meaning) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("meaning", meaning);
        g.put("assertions", new LinkedHashMap<String, Boolean>());
        g.put("values", new LinkedHashMap<String, Object>());
        return g;
    }

    @SuppressWarnings("unchecked")
    private static void assertion(Map<String, Object> group, String name, boolean holds) {
        ((Map<String, Boolean>) group.get("assertions")).put(name, holds);
    }

    @SuppressWarnings("unchecked")
    private static void value(Map<String, Object> group, String name, Object value) {
        ((Map<String, Object>) group.get("values")).put(name, value);
    }

    @SuppressWarnings("unchecked")
    private static void collectFailed(String label, Map<String, Object> group, List<String> failed) {
        ((Map<String, Boolean>) group.get("assertions")).forEach((name, holds) -> { if (!holds) failed.add(label + "." + name); });
    }

    /**
     * SHA-256 manifest of every regular file under {@code root}, in {@code sha256sum -c} format. With {@code copyTo}, each
     * file is first copied there and the copy's digest must equal the original's.
     */
    private static Map<String, Object> manifest(Path root, Path copyTo, Path manifestFile) throws IOException {
        List<String> lines = new ArrayList<>();
        long files = 0, bytes = 0;
        List<Path> paths;
        try (var walk = Files.walk(root)) { paths = walk.sorted().toList(); }
        for (Path p : paths) {
            Path rel = root.relativize(p);
            if (Files.isDirectory(p)) {
                if (copyTo != null) Files.createDirectories(copyTo.resolve(rel.toString()));
                continue;
            }
            if (!Files.isRegularFile(p)) continue;
            String digest = sha256(p);
            if (copyTo != null) {
                Path target = copyTo.resolve(rel.toString());
                Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
                if (!digest.equals(sha256(target))) throw new IOException("retained copy of " + rel + " differs from the original");
            }
            lines.add(digest + "  " + rel);
            files++;
            bytes += Files.size(p);
        }
        Files.write(manifestFile, lines);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("manifest", manifestFile.toString());
        m.put("files", files);
        m.put("bytes", bytes);
        return m;
    }

    private static String sha256(Path p) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        try (InputStream in = Files.newInputStream(p)) {
            byte[] buffer = new byte[65536];
            for (int read; (read = in.read(buffer)) > 0; ) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String dumpThreads(Path file) {
        try {
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                    .dumpThreads(file.toAbsolutePath().toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
            return file.toString();
        } catch (Throwable t) {
            return "thread dump failed: " + t;
        }
    }

    private static String stack(Throwable t) {
        StringWriter w = new StringWriter();
        t.printStackTrace(new PrintWriter(w));
        return w.toString();
    }

    private static List<Long> pct(long[] sorted) {
        if (sorted.length == 0) return List.of();
        return List.of(sorted[(int) Math.floor(0.50 * (sorted.length - 1))], sorted[(int) Math.floor(0.99 * (sorted.length - 1))], sorted[sorted.length - 1]);
    }

    private static double count(SimpleMeterRegistry meters, String name) {
        return meters.find(name).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private static Map<String, Object> timers(SimpleMeterRegistry meters) {
        Map<String, Object> t = new TreeMap<>();
        for (Timer timer : meters.find("gateway.usage.journal.io.wait").timers()) t.put("io.wait", timerStats(timer));
        for (Timer timer : meters.find("gateway.usage.journal.io.duration").timers()) t.put("io.duration." + timer.getId().getTag("op"), timerStats(timer));
        for (Timer timer : meters.find("gateway.usage.journal.admission.duration").timers())
            t.put("admission." + timer.getId().getTag("outcome") + "." + timer.getId().getTag("reason"), timerStats(timer));
        return t;
    }

    private static Map<String, Object> timerStats(Timer timer) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", timer.count());
        m.put("mean_ms", timer.mean(TimeUnit.MILLISECONDS));
        m.put("max_ms", timer.max(TimeUnit.MILLISECONDS));
        HistogramSnapshot snap = timer.takeSnapshot();
        for (ValueAtPercentile v : snap.percentileValues()) m.put("p" + v.percentile(), v.value(TimeUnit.MILLISECONDS));
        Map<String, Double> le = new LinkedHashMap<>();
        for (var b : snap.histogramCounts()) le.put("le_" + (long) b.bucket(TimeUnit.MILLISECONDS) + "ms", b.count());
        if (!le.isEmpty()) m.put("cumulative_buckets", le);
        return m;
    }

    private static void deleteTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
