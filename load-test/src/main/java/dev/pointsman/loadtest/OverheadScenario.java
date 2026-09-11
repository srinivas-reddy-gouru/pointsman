package dev.pointsman.loadtest;

import org.HdrHistogram.Histogram;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;

import static dev.pointsman.loadtest.SoakScenario.GATEWAY_A;
import static dev.pointsman.loadtest.SoakScenario.HTTP;
import static dev.pointsman.loadtest.SoakScenario.JSON;
import static dev.pointsman.loadtest.SoakScenario.env;
import static dev.pointsman.loadtest.SoakScenario.log;

/**
 * The ISOLATED GATEWAY-OVERHEAD benchmark: the number for docs/benchmarks.md and the
 * "overhead p99" launch question. The v0.3.0 soak measured end-to-end latency against a stub
 * injecting ~250 ms lognormal provider latency: correct for the leak test, useless as an overhead
 * number (p99 dominated by simulated upstream). This scenario removes the provider from the
 * equation:
 *
 * <ol>
 *   <li><b>direct</b>: the harness calls a ZERO-DELAY WireMock mapping directly at the target
 *       RPS. This is the floor: loopback HTTP + WireMock + the harness's own client overhead.</li>
 *   <li><b>gateway (miss)</b>: the same requests through the FULL gateway path (auth,
 *       guardrails, cache miss+store, rate-limit admit, the same zero-delay provider,
 *       reconcile), served by a row-backed provider pointing at the instant mapping.</li>
 *   <li><b>gateway (cache hit)</b>: a small fixed prompt set, pre-populated, so the cache serves
 *       every measured request: no provider hop at all: the "cached responses add ~X ms" number.</li>
 * </ol>
 *
 * <b>Overhead = gateway minus direct, per percentile, from the HdrHistograms.</b> Percentiles are
 * never averaged; both distributions are reported and the delta is the percentile-wise difference
 * (overhead p99 := gwP99 minus directP99), stated as such in the doc.
 *
 * <p>Same box, same RPS, back-to-back legs, warmup discarded per leg. Sanity gates (99.9% 2xx per
 * leg; hit leg 95% X-Cache hits) fail the run loudly rather than record garbage.
 *
 * <p><b>ARMS.</b> The feature set is no longer fixed. {@code ARM} labels the run and
 * {@link #flagLine()} records what was actually on, both in the markdown block and in the CSV
 * row, so a number carries its own conditions. The shipped arm is everything on; the ladder
 * (run-ladder.sh) walks from forwarding-only up to it, and the comparable-to-competitors figure
 * is the first rung rather than this file's old assumption that every run was the last one. An
 * arm with the cache off has NO hit leg: it is skipped rather than measured as zero.
 *
 * <p>HTTP-only, own pom, never in the default suite, like every scenario here.
 */
public final class OverheadScenario {

    static final int RPS = Integer.parseInt(env("RPS", "50"));
    static final int WARMUP_SEC = Integer.parseInt(env("WARMUP_SEC", "60"));
    static final int MEASURE_MIN = Integer.parseInt(env("MEASURE_MIN", "5"));
    static final int HIT_SET = Integer.parseInt(env("HIT_SET", "20"));
    static final String WIREMOCK_URL = env("WIREMOCK_URL", "http://localhost:8089");
    static final Path BENCHMARKS_MD = Path.of(env("BENCHMARKS_MD", "../docs/benchmarks.md"));

    static final String INSTANT_DIRECT = WIREMOCK_URL + "/instant/v1/chat/completions";
    static final String GATEWAY_CHAT = GATEWAY_A + "/v1/chat/completions";

    /** {@code stageDelta} is this leg's OWN stage counts: the scrape at the end minus the scrape at
     *  the start, because gateway_stage_seconds is cumulative across legs and across runs. */
    record Leg(String name, Histogram latencies, Map<Integer, AtomicLong> statuses,
               Map<String, AtomicLong> cacheHeaders, long sent, Map<String, Double> stageDelta,
               Map<String, double[]> stageMs) { }

    /** Whether the arm sends a key at all. An arm measuring "no auth" must not send one: a valid
     *  key is still resolved when require-virtual-key is false, so leaving the header on would
     *  price key lookup into a rung that claims not to have it. */
    static final boolean SEND_AUTH = Boolean.parseBoolean(env("SEND_AUTH", "true"));

    /** Whether this arm has a cache at all; drives whether a HIT leg exists to measure. */
    static final boolean CACHE_ON = Boolean.parseBoolean(env("CACHE_ENABLED", "true"));

    public static void main(String[] args) throws Exception {
        log("overhead config: RPS=%d warmup=%ds measure=%dmin hitSet=%d gateway=%s"
                .formatted(RPS, WARMUP_SEC, MEASURE_MIN, HIT_SET, GATEWAY_A));
        SoakScenario.waitForHealth(GATEWAY_A);
        SoakScenario.ensureSetup();
        setUpBenchProvider();

        // Back-to-back legs, identical load shape. Direct first (the floor), then the gateway
        // paths: same box state progression for all three.
        Leg direct = runLeg("direct (WireMock, no gateway)", OverheadScenario::directRequest);
        Leg gwMiss = runLeg("gateway (full path, cache MISS)", OverheadScenario::gatewayMissRequest);
        // A cache-off arm has no hit leg. Running one would drive the hit-rate sanity gate to fail
        // on an arm that is CORRECT to have no hits, turning an honest configuration into a red
        // run - and a zeroed hit row would read as "cache hits cost nothing" rather than "there
        // were none". The ladder's first four rungs take this path.
        Leg gwHit = null;
        if (CACHE_ON) {
            populateHitSet();
            gwHit = runLeg("gateway (cache HIT)", OverheadScenario::gatewayHitRequest);
        } else {
            log("cache is OFF for this arm: the HIT leg is skipped, not zeroed");
        }

        boolean pass = sane(direct) & sane(gwMiss) & (gwHit == null || saneHits(gwHit));
        report(direct, gwMiss, gwHit, pass);
        System.exit(pass ? 0 : 1);
    }

    // -- the three request shapes ------------------------------------

    /** Direct-to-stub: same body, same client, no gateway: the floor the deltas subtract. */
    static HttpRequest directRequest(long n) {
        return HttpRequest.newBuilder(URI.create(INSTANT_DIRECT))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body("bench-model", uniquePrompt(n))))
                .build();
    }

    /** Full gateway path, unique prompts, so every request is a cache MISS + store. */
    static HttpRequest gatewayMissRequest(long n) {
        return withAuth(HttpRequest.newBuilder(URI.create(GATEWAY_CHAT))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json"))
                .POST(HttpRequest.BodyPublishers.ofString(body("bench-model", uniquePrompt(n))))
                .build();
    }

    /** Adds the bearer key unless this arm is measuring the no-auth path. */
    static HttpRequest.Builder withAuth(HttpRequest.Builder b) {
        return SEND_AUTH ? b.header("Authorization", "Bearer " + SoakScenario.apiKey) : b;
    }

    /** The fixed prompt set, pre-populated, so every measured request served from cache. */
    static HttpRequest gatewayHitRequest(long n) {
        return withAuth(HttpRequest.newBuilder(URI.create(GATEWAY_CHAT))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json"))
                .POST(HttpRequest.BodyPublishers.ofString(body("bench-model", hitPrompt(n % HIT_SET))))
                .build();
    }

    static String body(String model, String prompt) {
        try {
            return JSON.writeValueAsString(Map.of(
                    "model", model,
                    "messages", List.of(Map.of("role", "user", "content", prompt))));
        } catch (IOException impossible) { throw new RuntimeException(impossible); }
    }

    /** Disjoint from every other scenario's corpus (they seed below 5M). */
    static String uniquePrompt(long n) {
        return SoakScenario.randomPrompt(5_000_000L + n);
    }

    static String hitPrompt(long slot) {
        return SoakScenario.randomPrompt(-9_000_000L - slot);
    }

    // -- one measured leg: open-loop ticker, warmup discarded, own histogram ----

    static Leg runLeg(String name, LongFunction<HttpRequest> requestFor) throws Exception {
        log("-- leg: %s, warmup %ds (discarded), measure %d min at %d RPS --"
                .formatted(name, WARMUP_SEC, MEASURE_MIN, RPS));
        Histogram latencies = new Histogram(TimeUnit.MINUTES.toMicros(1), 3);
        // Bracket the MEASURED window, not the warmup: the delta has to describe the same requests
        // the histogram does.
        Map<String, Double> stagesBefore;
        Map<Integer, AtomicLong> statuses = new ConcurrentHashMap<>();
        Map<String, AtomicLong> cacheHeaders = new ConcurrentHashMap<>();
        AtomicLong sent = new AtomicLong();
        AtomicLong inFlight = new AtomicLong();
        // Volatile-via-array flag the ticker lambda can see; flipped after warmup.
        boolean[] recording = { false };

        ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor();
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
        ticker.scheduleAtFixedRate(() -> {
            long n = sent.incrementAndGet();
            boolean record = recording[0];
            vthreads.submit(() -> {
                inFlight.incrementAndGet();
                long start = System.nanoTime();
                try {
                    HttpResponse<String> res = HTTP.send(requestFor.apply(n), HttpResponse.BodyHandlers.ofString());
                    if (record) {
                        long micros = (System.nanoTime() - start) / 1_000;
                        synchronized (latencies) {
                            latencies.recordValue(Math.min(micros, latencies.getHighestTrackableValue()));
                        }
                        statuses.computeIfAbsent(res.statusCode(), k -> new AtomicLong()).incrementAndGet();
                        cacheHeaders.computeIfAbsent(res.headers().firstValue("X-Cache").orElse("(absent)"),
                                k -> new AtomicLong()).incrementAndGet();
                    }
                } catch (Exception e) {
                    if (record) statuses.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
                } finally {
                    inFlight.decrementAndGet();
                }
            });
        }, 0, 1_000_000_000L / RPS, TimeUnit.NANOSECONDS);

        Thread.sleep(Duration.ofSeconds(WARMUP_SEC));
        stagesBefore = RunFacts.stageCounts(GATEWAY_A);
        Map<String, java.util.TreeMap<Double, Double>> bucketsBefore = RunFacts.stageBuckets(GATEWAY_A);
        recording[0] = true;
        Thread.sleep(Duration.ofMinutes(MEASURE_MIN));
        Map<String, Double> stagesAfter = RunFacts.stageCounts(GATEWAY_A);
        Map<String, java.util.TreeMap<Double, Double>> bucketsAfter = RunFacts.stageBuckets(GATEWAY_A);
        ticker.shutdownNow();
        long deadline = System.currentTimeMillis() + 30_000;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(100);
        vthreads.shutdownNow();

        Histogram copy;
        synchronized (latencies) { copy = latencies.copy(); }
        log("%s: %d samples, p50=%.2fms p99=%.2fms p99.9=%.2fms max=%.2fms, statuses=%s, X-Cache=%s"
                .formatted(name, copy.getTotalCount(),
                        ms(copy, 50), ms(copy, 99), ms(copy, 99.9), copy.getMaxValue() / 1000.0,
                        statuses, cacheHeaders));
        Map<String, Double> stageDelta = RunFacts.stageDelta(stagesBefore, stagesAfter);
        if (!stageDelta.isEmpty()) {
            log("%s stages: %s".formatted(name, stageDelta));
        }
        // Per-stage p50 and p99 for THIS leg's traffic, interpolated from the bucket delta. The
        // subtraction matters as much here as it does for the counts: the histogram is cumulative,
        // so an end-only read would describe warmup and every earlier leg too.
        Map<String, double[]> stageMs = new java.util.LinkedHashMap<>();
        RunFacts.bucketDelta(bucketsBefore, bucketsAfter).forEach((stage, buckets) ->
                stageMs.put(stage, new double[] {
                        RunFacts.stageQuantileMs(buckets, 0.50),
                        RunFacts.stageQuantileMs(buckets, 0.99) }));
        if (!stageMs.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            stageMs.forEach((stage, q) -> sb.append("%s p50=%.2fms p99=%.2fms  "
                    .formatted(stage, q[0], q[1])));
            log("%s stage latency: %s".formatted(name, sb.toString().trim()));
        }
        return new Leg(name, copy, statuses, cacheHeaders, copy.getTotalCount(), stageDelta, stageMs);
    }

    static double ms(Histogram h, double pct) {
        return h.getValueAtPercentile(pct) / 1000.0;
    }

    // -- setup -------------------------------------------------------

    /** The instant provider as a ROW (registry Phase 2) + a priced model, all via the admin API. */
    static void setUpBenchProvider() throws Exception {
        String auth = "Basic " + java.util.Base64.getEncoder().encodeToString(
                (SoakScenario.ADMIN_USER + ":" + SoakScenario.ADMIN_PASS).getBytes(StandardCharsets.UTF_8));
        String providerId = null;
        for (var p : Phase2ChurnScenario.getJson(GATEWAY_A + "/admin/registry/providers", auth)) {
            if ("bench-instant".equals(p.get("name").asText())) {
                providerId = p.get("id").asText();
            }
        }
        if (providerId == null) {
            SoakScenario.postJson(GATEWAY_A + "/admin/registry/providers", auth, Map.of(
                    "name", "bench-instant",
                    "adapter_type", "openai_compatible",
                    "base_url", WIREMOCK_URL + "/instant",
                    "credential_ref", "env:HOME",
                    "quirks", Map.of(),
                    "extra_headers", Map.of(),
                    "timeout_ms", 10_000,
                    "enabled", true), 201);
        }
        SoakScenario.postJsonTolerating409(GATEWAY_A + "/admin/registry/models", auth, Map.ofEntries(
                Map.entry("provider_name", "bench-instant"),
                Map.entry("model_id", "bench-model"),
                Map.entry("input_per1k", new BigDecimal("0.0002")),
                Map.entry("output_per1k", new BigDecimal("0.0006")),
                Map.entry("context_window", 128_000),
                Map.entry("capabilities", Map.of()),
                Map.entry("enabled", true)), 201);
        Thread.sleep(1_500);

        HttpResponse<String> smoke = HTTP.send(gatewayMissRequest(-1), HttpResponse.BodyHandlers.ofString());
        // Assert CONTENT, not just status: a router fallback also returns 200 (it did; the h2c
        // RST_STREAM bug hid behind exactly that), but only the instant mapping says this.
        if (smoke.statusCode() != 200 || !smoke.body().contains("Instant answer")) {
            throw new IllegalStateException("bench smoke did not come from the instant stub, "
                    + "status " + smoke.statusCode() + ", body: " + smoke.body());
        }
        log("bench-instant row live: smoke 200 with instant-stub content");
    }

    /** One pass over the fixed prompt set so the HIT leg starts from a populated cache. */
    static void populateHitSet() throws Exception {
        for (int i = 0; i < HIT_SET; i++) {
            HTTP.send(gatewayHitRequest(i), HttpResponse.BodyHandlers.ofString());
        }
        Thread.sleep(1_000);   // async cache stores settle
        log("hit set populated (%d prompts)".formatted(HIT_SET));
    }

    // -- sanity gates ------------------------------------------------

    static boolean sane(Leg leg) {
        long ok = leg.statuses().getOrDefault(200, new AtomicLong()).get();
        boolean pass = leg.sent() > 0 && ok >= leg.sent() * 999 / 1000;
        if (!pass) log("SANITY FAIL on %s: only %d/%d 2xx".formatted(leg.name(), ok, leg.sent()));
        return pass;
    }

    static boolean saneHits(Leg leg) {
        long hits = leg.cacheHeaders().entrySet().stream()
                .filter(e -> e.getKey().toUpperCase().contains("HIT"))
                .mapToLong(e -> e.getValue().get()).sum();
        boolean pass = sane(leg) && hits >= leg.sent() * 95 / 100;
        if (!pass) log("SANITY FAIL on %s: only %d/%d cache hits".formatted(leg.name(), hits, leg.sent()));
        return pass;
    }

    // -- report ------------------------------------------------------

    static void report(Leg direct, Leg gwMiss, Leg gwHit, boolean pass) throws Exception {
        String sha = RunFacts.gitSha();
        String cpu = RunFacts.cpuModel();
        String host = RunFacts.hostKind();
        String flags = flagLine();
        long peakRss = -1;
        double cpuSecs = -1;
        java.util.Map<String, Long> nmt = java.util.Map.of();
        for (long pid : RunFacts.gatewayPids()) {
            long rss = RunFacts.peakRssMb(pid);
            if (rss > peakRss) {
                // Take the native-memory picture from the SAME process the peak came from, or the
                // residual would be one JVM's RSS minus another JVM's accounting.
                peakRss = rss;
                nmt = RunFacts.nativeMemoryCommittedKb(pid);
            }
            double secs = RunFacts.cpuSeconds(pid);
            if (secs >= 0) {
                cpuSecs = Math.max(cpuSecs, secs);
            }
        }
        String unaccounted = RunFacts.unaccountedCell(peakRss, nmt);
        // gwHit is null on every cache-off arm, which is the ladder's first three rungs. This
        // line dereferenced it unguarded: the arm would run its full 18 minutes and then die
        // at report time with the measurement already taken and nothing written.
        long gatewayRequests = gwMiss.sent() + (gwHit == null ? 0 : gwHit.sent());
        double cpuPerK = (cpuSecs >= 0 && gatewayRequests > 0)
                ? cpuSecs / (gatewayRequests / 1000.0) : -1;
        writeCsv(direct, gwMiss, gwHit, pass, sha, host, cpu, flags, peakRss, cpuPerK, nmt, unaccounted);

        log("------------ OVERHEAD RESULT ------------");
        log("overhead (gateway MISS minus direct): p50 %+.2fms p99 %+.2fms p99.9 %+.2fms".formatted(
                ms(gwMiss.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwMiss.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwMiss.latencies(), 99.9) - ms(direct.latencies(), 99.9)));
        if (gwHit != null) {
            log("overhead (gateway HIT minus direct):  p50 %+.2fms p99 %+.2fms p99.9 %+.2fms".formatted(
                    ms(gwHit.latencies(), 50) - ms(direct.latencies(), 50),
                    ms(gwHit.latencies(), 99) - ms(direct.latencies(), 99),
                    ms(gwHit.latencies(), 99.9) - ms(direct.latencies(), 99.9)));
        } else {
            log("no HIT leg on this arm (cache off)");
        }
        log("VERDICT: " + (pass ? "PASS (sanity gates met)" : "FAIL (sanity gates)"));

        String md = """

        ## Run %s (arm: %s)

        | | |
        |---|---|
        | arm | `%s` |
        | gateway commit | `%s` |
        | host | %s, %s, %d cores, harness JVM %s |
        | gateway JVMs | Java 21, two local JVMs, single instance targeted (%s); heap and collector are in the flags row |
        | gateway JVM cost | peak RSS %s, CPU %s per 1000 gateway requests |
        | native memory (committed, jcmd) | %s |
        | unaccounted (peak RSS minus the JVM's own committed total) | %s |
        | provider stub | WireMock `/instant/...`, ZERO injected delay |
        | load | open-loop %d RPS, %d s warmup discarded, %d min measured per leg, back-to-back legs |
        | flags | %s |
        | serving path | row-backed provider (registry Phase 2 dynamic adapter), no quirks |

        | leg | samples | p50 | p99 | p99.9 | max | X-Cache |
        |---|---|---|---|---|---|---|
        | direct (no gateway) | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | n/a |
        | gateway, cache MISS | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | %s |
        %s

        **Overhead (percentile-wise delta, gateway minus direct):**

        | path | p50 | p99 | p99.9 |
        |---|---|---|---|
        | full path (miss + provider hop) | %+.2f ms | %+.2f ms | %+.2f ms |
        %s

        Per-stage counts for this run's measured windows (deltas, not cumulative):
        miss %s; hit %s.

        Sanity: %s. Statuses: direct %s, miss %s, hit %s.
        """.formatted(
                Instant.now(), RunFacts.ARM, RunFacts.ARM, sha,
                host, cpu,
                Runtime.getRuntime().availableProcessors(), System.getProperty("java.version"),
                GATEWAY_A,
                peakRss < 0 ? "unavailable on this host" : peakRss + " MB",
                cpuPerK < 0 ? "unavailable on this host" : "%.2f s".formatted(cpuPerK),
                nmt.isEmpty() ? "not tracked (NativeMemoryTracking off)"
                        : RunFacts.nativeMemorySummary(nmt) + " (KB)",
                unaccounted,
                RPS, WARMUP_SEC, MEASURE_MIN, flags,
                direct.sent(), ms(direct.latencies(), 50), ms(direct.latencies(), 99),
                ms(direct.latencies(), 99.9), direct.latencies().getMaxValue() / 1000.0,
                gwMiss.sent(), ms(gwMiss.latencies(), 50), ms(gwMiss.latencies(), 99),
                ms(gwMiss.latencies(), 99.9), gwMiss.latencies().getMaxValue() / 1000.0, gwMiss.cacheHeaders(),
                hitRow(gwHit),
                ms(gwMiss.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwMiss.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwMiss.latencies(), 99.9) - ms(direct.latencies(), 99.9),
                hitDeltaRow(gwHit, direct),
                stages(gwMiss), gwHit == null ? "n/a (cache off)" : stages(gwHit),
                pass ? "PASS" : "FAIL",
                direct.statuses(), gwMiss.statuses(),
                gwHit == null ? "n/a (cache off)" : gwHit.statuses().toString());
        Files.writeString(BENCHMARKS_MD, md, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended to " + BENCHMARKS_MD);
    }

    /**
     * Which features this arm actually ran with, read from the SAME env the launcher set them
     * from. Derived, never typed: the old block hardcoded "auth ON ... rate limiting ON", which was
     * true the day it was written and silently wrong for any arm that turned something off.
     */
    static String flagLine() {
        return "gc=" + env("GC", "g1")
                + ", heap=" + env("HEAP_MIN", "256m") + "-" + env("HEAP_MAX", "512m")
                + ", auth=" + env("AUTH_ENABLED", "true")
                + " (key sent: " + SEND_AUTH + ")"
                + ", limits+budgets=" + env("REDIS_ENABLED", "true")
                + ", guardrails=" + env("GUARDRAILS_ENABLED", "true")
                + ", cache=" + env("CACHE_ENABLED", "true")
                + ", otel=" + env("OTEL_ENABLED", "true")
                + ", embedder=" + env("CACHE_EMBEDDER", "hashing");
    }

    /**
     * One CSV row per arm, appended under load-test/results/.
     *
     * <p>THE MARKDOWN MUST NEVER BE THE ONLY RECORD OF A NUMBER. A block in a document is read by
     * people and by nothing else; charts, regressions and the feature-cost table all need the
     * values as data. The header is written once, on creation, so appending arms across days
     * produces one table rather than a pile of fragments.
     */
    static void writeCsv(Leg direct, Leg gwMiss, Leg gwHit, boolean pass, String sha,
                         String host, String cpu, String flags, long peakRssMb, double cpuPerK,
                         java.util.Map<String, Long> nmt, String unaccountedMb)
            throws IOException {
        Path dir = Path.of(env("RESULTS_DIR", "results"));
        Files.createDirectories(dir);
        Path csv = dir.resolve("overhead.csv");
        boolean fresh = !Files.exists(csv);
        String header = "timestamp,arm,commit,host,cpu,flags,pass,rps,measure_min,"
                + "direct_samples,direct_p50_ms,direct_p99_ms,direct_p999_ms,direct_max_ms,"
                + "miss_samples,miss_p50_ms,miss_p99_ms,miss_p999_ms,miss_max_ms,"
                + "hit_samples,hit_p50_ms,hit_p99_ms,hit_p999_ms,hit_max_ms,"
                + "overhead_miss_p50_ms,overhead_miss_p99_ms,overhead_miss_p999_ms,"
                + "overhead_hit_p50_ms,overhead_hit_p99_ms,overhead_hit_p999_ms,"
                + "peak_rss_mb,cpu_seconds_per_1k_gateway_requests,"
                + "nmt_committed_kb,unaccounted_mb,miss_2xx,miss_other,stages_miss_ms,stages_hit_ms,"
                + "stages_miss,stages_hit\n";
        String row = String.join(",",
                Instant.now().toString(), q(RunFacts.ARM), q(sha), q(host), q(cpu), q(flags),
                pass ? "PASS" : "FAIL", String.valueOf(RPS), String.valueOf(MEASURE_MIN),
                legCells(direct), legCells(gwMiss),
                gwHit == null ? emptyLegCells() : legCells(gwHit),
                delta(gwMiss, direct, 50), delta(gwMiss, direct, 99), delta(gwMiss, direct, 99.9),
                gwHit == null ? "" : delta(gwHit, direct, 50),
                gwHit == null ? "" : delta(gwHit, direct, 99),
                gwHit == null ? "" : delta(gwHit, direct, 99.9),
                peakRssMb < 0 ? "" : String.valueOf(peakRssMb),
                cpuPerK < 0 ? "" : "%.4f".formatted(cpuPerK),
                q(RunFacts.nativeMemorySummary(nmt)),
                q(unaccountedMb),
                // The served/shed split, so a throughput sweep is chart-traceable from the CSV alone;
                // the first sweep had to read it back out of console logs.
                String.valueOf(statusCount(gwMiss, true)), String.valueOf(statusCount(gwMiss, false)),
                q(stageMs(gwMiss)), q(gwHit == null ? "" : stageMs(gwHit)),
                q(stages(gwMiss)), q(gwHit == null ? "" : stages(gwHit))) + "\n";
        // SCHEMA DRIFT, which this file produced once and will not again. The header is written
        // only when the CSV is new, so adding a column and appending to an existing file yields
        // rows with more fields than the header names - and every reader that zips header to row
        // then mislabels every column after the insertion point. Rather than silently append,
        // rotate: the old file keeps its own header and its own rows, and the new schema starts a
        // new file.
        if (!fresh) {
            String existing = Files.readAllLines(csv).isEmpty() ? "" : Files.readAllLines(csv).get(0);
            if (!existing.equals(header.strip())) {
                Path rotated = dir.resolve("overhead-" + System.currentTimeMillis() + ".csv");
                Files.move(csv, rotated);
                log("CSV SCHEMA CHANGED: previous rows moved to " + rotated.getFileName()
                        + " so the header keeps matching its rows");
                fresh = true;
            }
        }
        if (fresh) {
            Files.writeString(csv, header, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        Files.writeString(csv, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended a row to " + csv.toAbsolutePath());
    }

    /** The hit leg's table row, or a row that says plainly why there is not one. */
    private static String hitRow(Leg gwHit) {
        if (gwHit == null) {
            return "| gateway, cache HIT | n/a | n/a | n/a | n/a | n/a | cache off on this arm |";
        }
        return "| gateway, cache HIT | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | %s |".formatted(
                gwHit.sent(), ms(gwHit.latencies(), 50), ms(gwHit.latencies(), 99),
                ms(gwHit.latencies(), 99.9), gwHit.latencies().getMaxValue() / 1000.0,
                gwHit.cacheHeaders());
    }

    private static String hitDeltaRow(Leg gwHit, Leg direct) {
        if (gwHit == null) {
            return "| cache hit (no provider hop) | n/a | n/a | n/a |";
        }
        return "| cache hit (no provider hop) | %+.2f ms | %+.2f ms | %+.2f ms |".formatted(
                ms(gwHit.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwHit.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwHit.latencies(), 99.9) - ms(direct.latencies(), 99.9));
    }

    /** Five empty cells, so a cache-off arm's row keeps the column count without inventing zeros. */
    private static String emptyLegCells() {
        return ",,,,";
    }

    private static String legCells(Leg leg) {
        return String.join(",", String.valueOf(leg.sent()),
                "%.3f".formatted(ms(leg.latencies(), 50)),
                "%.3f".formatted(ms(leg.latencies(), 99)),
                "%.3f".formatted(ms(leg.latencies(), 99.9)),
                "%.3f".formatted(leg.latencies().getMaxValue() / 1000.0));
    }

    private static String delta(Leg gateway, Leg direct, double pct) {
        return "%.3f".formatted(ms(gateway.latencies(), pct) - ms(direct.latencies(), pct));
    }

    /** Requests in this leg with (or without) a 2xx status. */
    private static long statusCount(Leg leg, boolean twoXx) {
        return leg.statuses().entrySet().stream()
                .filter(e -> (e.getKey() >= 200 && e.getKey() < 300) == twoXx)
                .mapToLong(e -> e.getValue().get()).sum();
    }

    /** This leg's OWN per-stage p50/p99 in ms, as "stage=p50/p99" inside one quoted CSV cell. */
    private static String stageMs(Leg leg) {
        if (leg == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        leg.stageMs().forEach((stage, q) -> {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(stage).append('=').append("%.2f/%.2f".formatted(q[0], q[1]));
        });
        return sb.toString();
    }

    /** This leg's OWN stage counts, as "stage=count stage=count" inside one quoted CSV cell. */
    private static String stages(Leg leg) {
        if (leg == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        leg.stageDelta().forEach((stage, count) -> {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(stage).append('=').append("%.0f".formatted(count));
        });
        return sb.toString();
    }

    /** CSV quoting: these cells carry commas by construction (the flag line, the CPU model). */
    private static String q(String value) {
        return '"' + (value == null ? "" : value.replace("\"", "\"\"")) + '"';
    }

    private OverheadScenario() { }
}
