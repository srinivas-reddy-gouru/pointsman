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
import java.util.concurrent.atomic.AtomicBoolean;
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
 *   <li><b>gateway (read bypass)</b>: skip cache reads with {@code X-Cache-Control: no-cache};
 *       eligible asynchronous stores and embedding still run. This is not {@code no-store}.</li>
 *   <li><b>gateway (cache hit)</b>: a small fixed prompt set, pre-populated, so the cache serves
 *       every measured request: no provider hop at all: the "cached responses add ~X ms" number.</li>
 * </ol>
 *
 * <b>Reported delta = gateway minus direct, per percentile, from the HdrHistograms.</b> This is
 * a comparison of distributions, NOT the percentile of paired per-request added time. Percentiles are
 * never averaged; both distributions are reported and the delta is the percentile-wise difference
 * (overhead p99 := gwP99 minus directP99), stated as such in the doc.
 *
 * <p>Same box, same RPS, back-to-back legs, warmup discarded per leg. Sanity gates fail the run
 * loudly rather than record garbage, and since the September 2026 review (F06, F07) they count
 * what they claim to count: at least 99.9% 2xx of every attempt the window OFFERED (a timeout or
 * a refused connection is an attempt that failed, not a sample that never happened); at least 99%
 * {@code X-Cache: MISS} on the miss leg, with {@code X-Cache-Semantic} proving the cache was
 * consulted (or, on a cache-off arm, disabled); at least 99% {@code X-Cache-Semantic: bypassed}
 * on the no-cache leg; at least 95% hits on the hit leg. Latency percentiles are computed over
 * COMPLETED responses only, and the timeouts they exclude are reported beside them as censored.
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
               Map<String, AtomicLong> cacheHeaders, Map<String, AtomicLong> semanticHeaders,
               Attempts attempts, Map<String, Double> stageDelta,
               Map<String, double[]> stageMs) {
        /** The number of responses that produced a latency sample: the histogram's population. */
        long sent() {
            return latencies.getTotalCount();
        }
    }

    /**
     * Every request the measured window offered, by what became of it (F06). {@code offered} is
     * the ticks the generator fired inside the window; {@code started} the ones whose HTTP call
     * began; {@code completed} received a response of any status (and only those enter the
     * latency histogram); {@code timedOut} hit the client's 10 s timeout (reported as CENSORED,
     * never given an invented latency); {@code transportFailed} raised anything else (a refused
     * connection, a reset); {@code outstanding} were still in flight when the drain deadline
     * passed. {@code dropped()} is offered minus started: ticks the generator could not launch.
     * The success gate's denominator is {@code offered}, the whole population, not the histogram.
     */
    record Attempts(long offered, long started, long completed, long timedOut,
                    long transportFailed, long outstanding) {
        long dropped() {
            return offered - started;
        }

        /** Shorthand for a leg whose every attempt completed: the shape most unit tests want. */
        static Attempts allCompleted(long n) {
            return new Attempts(n, n, n, 0, 0, 0);
        }

        @Override
        public String toString() {
            return "offered=%d started=%d completed=%d timed_out=%d transport_failed=%d outstanding=%d dropped=%d"
                    .formatted(offered, started, completed, timedOut, transportFailed, outstanding, dropped());
        }
    }

    /** The gate thresholds, in per-mille and per-cent, named so the doc and the code agree. */
    static final int OK_PER_MILLE = 999;
    static final int MISS_PER_CENT = Integer.parseInt(env("MISS_MIN_PCT", "99"));
    static final int BYPASS_PER_CENT = Integer.parseInt(env("BYPASS_MIN_PCT", "99"));
    static final int HIT_PER_CENT = 95;

    /** Whether the arm sends a key at all. An arm measuring "no auth" must not send one: a valid
     *  key is still resolved when require-virtual-key is false, so leaving the header on would
     *  price key lookup into a rung that claims not to have it. */
    static final boolean SEND_AUTH = Boolean.parseBoolean(env("SEND_AUTH", "true"));

    /** Whether this arm has a cache at all; drives whether a HIT leg exists to measure. */
    static final boolean CACHE_ON = Boolean.parseBoolean(env("CACHE_ENABLED", "true"));

    /** Whether to run the no-cache leg ({@code X-Cache-Control: no-cache}, the apples-to-apples
     *  arm docs/benchmarks.md describes). It costs one more measured window per arm; set
     *  NO_CACHE_LEG=false to skip it. Meaningless on a cache-off arm, where it is never run. */
    static final boolean NO_CACHE_LEG = Boolean.parseBoolean(env("NO_CACHE_LEG", "true"));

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
        // The no-cache leg: the same path with the cache block skipped by the caller's own
        // header, which is the only leg comparable to a gateway that has no cache at all. Its
        // gate reads X-Cache-Semantic, so a leg that claims to bypass proves it did.
        Leg gwNoCache = null;
        if (CACHE_ON && NO_CACHE_LEG) {
            gwNoCache = runLeg("gateway (no-cache, bypassed)", OverheadScenario::gatewayNoCacheRequest);
        } else {
            log(CACHE_ON ? "NO_CACHE_LEG=false: the no-cache leg is skipped"
                         : "cache is OFF for this arm: the no-cache leg is meaningless and skipped");
        }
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

        boolean pass = sane(direct) & sane(gwMiss) & saneMisses(gwMiss, CACHE_ON)
                & (gwNoCache == null || (sane(gwNoCache) & saneBypass(gwNoCache)))
                & (gwHit == null || saneHits(gwHit));
        report(direct, gwMiss, gwNoCache, gwHit, pass);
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

    /** Unique prompts with cache reads bypassed by the caller. Eligible responses still enter
     *  the asynchronous cache-store path, including embedding; no-store disables both paths. */
    static HttpRequest gatewayNoCacheRequest(long n) {
        return withAuth(HttpRequest.newBuilder(URI.create(GATEWAY_CHAT))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("X-Cache-Control", "no-cache"))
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
                    // The semantic-cache arm requires an explicitly deterministic request.
                    // An omitted temperature preserves provider sampling and skips L2 by default.
                    "temperature", 0.0,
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
        Map<String, AtomicLong> semanticHeaders = new ConcurrentHashMap<>();
        AtomicLong sent = new AtomicLong();
        AtomicLong inFlight = new AtomicLong();
        // The window's own population, by outcome (F06). Membership is decided by the flag the
        // TICK captured, so a request started inside the window and finished after it still
        // belongs to the window, and one ticked after the window never does.
        AtomicLong offered = new AtomicLong();
        AtomicLong started = new AtomicLong();
        AtomicLong completed = new AtomicLong();
        AtomicLong timedOut = new AtomicLong();
        AtomicLong transportFailed = new AtomicLong();
        AtomicLong inFlightRecorded = new AtomicLong();
        // Publish window boundaries to the ticker thread; an array element is not volatile.
        AtomicBoolean recording = new AtomicBoolean();

        ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor();
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
        ticker.scheduleAtFixedRate(() -> {
            long n = sent.incrementAndGet();
            boolean record = recording.get();
            if (record) offered.incrementAndGet();
            vthreads.submit(() -> {
                inFlight.incrementAndGet();
                if (record) {
                    started.incrementAndGet();
                    inFlightRecorded.incrementAndGet();
                }
                long start = System.nanoTime();
                try {
                    HttpResponse<String> res = HTTP.send(requestFor.apply(n), HttpResponse.BodyHandlers.ofString());
                    if (record) {
                        long micros = (System.nanoTime() - start) / 1_000;
                        synchronized (latencies) {
                            latencies.recordValue(Math.min(micros, latencies.getHighestTrackableValue()));
                        }
                        completed.incrementAndGet();
                        statuses.computeIfAbsent(res.statusCode(), k -> new AtomicLong()).incrementAndGet();
                        cacheHeaders.computeIfAbsent(res.headers().firstValue("X-Cache").orElse("(absent)"),
                                k -> new AtomicLong()).incrementAndGet();
                        semanticHeaders.computeIfAbsent(
                                res.headers().firstValue("X-Cache-Semantic").orElse("(absent)"),
                                k -> new AtomicLong()).incrementAndGet();
                    }
                } catch (java.net.http.HttpTimeoutException e) {
                    // CENSORED, not measured: the histogram must not carry an invented latency for
                    // a response that never came, and the gate must still see the attempt.
                    if (record) {
                        timedOut.incrementAndGet();
                        statuses.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
                    }
                } catch (Exception e) {
                    if (record) {
                        transportFailed.incrementAndGet();
                        statuses.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
                    }
                } finally {
                    inFlight.decrementAndGet();
                    if (record) inFlightRecorded.decrementAndGet();
                }
            });
        }, 0, 1_000_000_000L / RPS, TimeUnit.NANOSECONDS);

        Thread.sleep(Duration.ofSeconds(WARMUP_SEC));
        captureRawMetrics(name, "before");
        stagesBefore = RunFacts.stageCounts(GATEWAY_A);
        Map<String, java.util.TreeMap<Double, Double>> bucketsBefore = RunFacts.stageBuckets(GATEWAY_A);
        // The measured window ends on a MONOTONIC deadline, and the flag flips before anything
        // else happens, so a slow scrape or a stalled ticker cannot stretch the population.
        long windowEnd = System.nanoTime() + TimeUnit.MINUTES.toNanos(MEASURE_MIN);
        recording.set(true);
        while (System.nanoTime() < windowEnd) {
            Thread.sleep(Math.max(1, Math.min(1_000, TimeUnit.NANOSECONDS.toMillis(windowEnd - System.nanoTime()))));
        }
        recording.set(false);
        Map<String, Double> stagesAfter = RunFacts.stageCounts(GATEWAY_A);
        Map<String, java.util.TreeMap<Double, Double>> bucketsAfter = RunFacts.stageBuckets(GATEWAY_A);
        ticker.shutdownNow();
        captureRawMetrics(name, "after");
        // Await every attempt the window accepted before reading its counters: the client
        // timeout is 10 s, so 30 s is enough for each of them to complete, time out or fail.
        // Whatever is still in flight after that is counted as OUTSTANDING and fails the gate,
        // rather than vanishing from a population that claims to be complete.
        long deadline = System.currentTimeMillis() + 30_000;
        while (inFlightRecorded.get() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(100);
        long outstanding = Math.max(0, inFlightRecorded.get());
        vthreads.shutdownNow();
        Attempts attempts = new Attempts(offered.get(), started.get(), completed.get(),
                timedOut.get(), transportFailed.get(), outstanding);

        Histogram copy;
        synchronized (latencies) { copy = latencies.copy(); }
        log(("%s: %d completed samples, p50=%.2fms p99=%.2fms p99.9=%.2fms max=%.2fms (latency over "
                + "completed responses only; %d timed out, censored), attempts: %s, statuses=%s, "
                + "X-Cache=%s, X-Cache-Semantic=%s")
                .formatted(name, copy.getTotalCount(),
                        ms(copy, 50), ms(copy, 99), ms(copy, 99.9), copy.getMaxValue() / 1000.0,
                        attempts.timedOut(), attempts, statuses, cacheHeaders, semanticHeaders));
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
        return new Leg(name, copy, statuses, cacheHeaders, semanticHeaders, attempts, stageDelta, stageMs);
    }

    /** Optional raw boundary scrapes for independent timer analysis. These bracket the existing
     * count/bucket reads, so timer populations can differ slightly from client-window populations.
     * Raw snapshots are never advertised as paired per-request timings. */
    static void captureRawMetrics(String leg, String boundary) throws Exception {
        String directory = env("RAW_METRICS_DIR", "");
        if (directory.isBlank()) return;
        Path out = Path.of(directory);
        Files.createDirectories(out);
        String stem = leg.replaceAll("[^A-Za-z0-9]+", "-") + "-" + boundary;
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(
                URI.create(GATEWAY_A + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("metrics snapshot failed: " + response.statusCode());
        Files.writeString(out.resolve(stem + ".prom"), response.body(), StandardOpenOption.CREATE_NEW);
        Files.writeString(out.resolve(stem + ".utc"), Instant.now().toString(), StandardOpenOption.CREATE_NEW);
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
                Map.entry("capabilities", env("BENCH_TOKEN_ENCODING", "").isBlank() ? Map.of()
                        : Map.of("token_encoding", env("BENCH_TOKEN_ENCODING", ""))),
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

    /**
     * The success gate (F06): at least 99.9% of every attempt the window OFFERED came back 2xx.
     * The denominator is the whole population - a timeout, a refused connection, a request
     * still outstanding at the drain deadline and a tick the generator could not launch are all
     * attempts that did not succeed - never the histogram, which holds completed responses only.
     * Compared as {@code ok * 1000 >= offered * 999} so integer division cannot lend a request.
     */
    static boolean sane(Leg leg) {
        long offered = leg.attempts().offered();
        long ok = statusCount(leg, true);
        boolean pass = offered > 0 && ok * 1000 >= offered * OK_PER_MILLE;
        if (!pass) {
            log("SANITY FAIL on %s: %d/%d attempts 2xx (%s; statuses %s)"
                    .formatted(leg.name(), ok, offered, leg.attempts(), leg.statuses()));
        }
        return pass;
    }

    /**
     * The miss gate (F07): at least 99% of the completed responses carried {@code X-Cache: MISS},
     * and {@code X-Cache-Semantic} proves the cache did what the arm claims - consulted on a
     * cache-on arm, disabled on a cache-off one. A miss leg served from L2 (which happened once:
     * 498 of 500 requests never reached a provider) fails here and says what it saw.
     */
    static boolean saneMisses(Leg leg, boolean cacheOn) {
        long completed = leg.attempts().completed();
        long misses = count(leg.cacheHeaders(), "MISS");
        String expectedSemantic = cacheOn ? "consulted" : "disabled";
        long proved = count(leg.semanticHeaders(), expectedSemantic);
        boolean pass = completed > 0
                && misses * 100 >= completed * MISS_PER_CENT
                && proved * 100 >= completed * MISS_PER_CENT;
        if (!pass) {
            log("SANITY FAIL on %s: %d/%d X-Cache MISS, %d/%d X-Cache-Semantic %s; composition X-Cache=%s X-Cache-Semantic=%s"
                    .formatted(leg.name(), misses, completed, proved, completed, expectedSemantic,
                            leg.cacheHeaders(), leg.semanticHeaders()));
        }
        return pass;
    }

    /** The no-cache gate (F07): at least 99% {@code X-Cache-Semantic: bypassed}. */
    static boolean saneBypass(Leg leg) {
        long completed = leg.attempts().completed();
        long bypassed = count(leg.semanticHeaders(), "bypassed");
        boolean pass = completed > 0 && bypassed * 100 >= completed * BYPASS_PER_CENT;
        if (!pass) {
            log("SANITY FAIL on %s: %d/%d X-Cache-Semantic bypassed; composition X-Cache=%s X-Cache-Semantic=%s"
                    .formatted(leg.name(), bypassed, completed, leg.cacheHeaders(), leg.semanticHeaders()));
        }
        return pass;
    }

    /** The hit gate: at least 95% of completed responses were served from the cache. */
    static boolean saneHits(Leg leg) {
        long completed = leg.attempts().completed();
        long hits = leg.cacheHeaders().entrySet().stream()
                .filter(e -> e.getKey().toUpperCase().contains("HIT"))
                .mapToLong(e -> e.getValue().get()).sum();
        boolean pass = sane(leg) && completed > 0 && hits * 100 >= completed * HIT_PER_CENT;
        if (!pass) {
            log("SANITY FAIL on %s: %d/%d cache hits; composition X-Cache=%s"
                    .formatted(leg.name(), hits, completed, leg.cacheHeaders()));
        }
        return pass;
    }

    private static long count(Map<String, AtomicLong> composition, String value) {
        AtomicLong n = composition.get(value);
        return n == null ? 0 : n.get();
    }

    /** A composition map as one stable cell: {@code MISS=15000 HIT-L2=3}, sorted by key. */
    static String composition(Map<String, AtomicLong> map) {
        return map == null ? "" : map.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue().get())
                .reduce((a, b) -> a + " " + b).orElse("");
    }

    // -- report ------------------------------------------------------

    static void report(Leg direct, Leg gwMiss, Leg gwNoCache, Leg gwHit, boolean pass) throws Exception {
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
        long gatewayRequests = gwMiss.sent() + (gwHit == null ? 0 : gwHit.sent())
                + (gwNoCache == null ? 0 : gwNoCache.sent());
        double cpuPerK = (cpuSecs >= 0 && gatewayRequests > 0)
                ? cpuSecs / (gatewayRequests / 1000.0) : -1;
        writeCsv(direct, gwMiss, gwNoCache, gwHit, pass, sha, host, cpu, flags, peakRss, cpuPerK, nmt, unaccounted);

        log("------------ OVERHEAD RESULT ------------");
        log("overhead (gateway MISS minus direct): p50 %+.2fms p99 %+.2fms p99.9 %+.2fms".formatted(
                ms(gwMiss.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwMiss.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwMiss.latencies(), 99.9) - ms(direct.latencies(), 99.9)));
        if (gwNoCache != null) {
            log("overhead (gateway no-cache minus direct): p50 %+.2fms p99 %+.2fms p99.9 %+.2fms".formatted(
                    ms(gwNoCache.latencies(), 50) - ms(direct.latencies(), 50),
                    ms(gwNoCache.latencies(), 99) - ms(direct.latencies(), 99),
                    ms(gwNoCache.latencies(), 99.9) - ms(direct.latencies(), 99.9)));
        }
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
        | gateway target | Java 21, single instance targeted (%s); deployment topology is recorded separately; heap and collector are in the flags row |
        | gateway JVM cost | peak RSS %s, CPU %s per 1000 gateway requests |
        | native memory (committed, jcmd) | %s |
        | unaccounted (peak RSS minus the JVM's own committed total) | %s |
        | provider stub | WireMock `/instant/...`, ZERO injected delay |
        | load | open-loop %d RPS, %d s warmup discarded, %d min measured per leg, back-to-back legs |
        | flags | %s |
        | serving path | row-backed provider (registry Phase 2 dynamic adapter), no quirks |

        | leg | completed samples | p50 | p99 | p99.9 | max | X-Cache | X-Cache-Semantic |
        |---|---|---|---|---|---|---|---|
        | direct (no gateway) | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | n/a | n/a |
        | gateway, cache MISS | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | %s | %s |
        %s
        %s

        Latency percentiles are over COMPLETED responses; timeouts are censored and counted in the
        attempts line below, never given a latency.

        **Overhead (percentile-wise delta of the two distributions, gateway minus direct; a p99
        difference, not the p99 of per-request added time):**

        | path | p50 | p99 | p99.9 |
        |---|---|---|---|
        | full path (miss + provider hop) | %+.2f ms | %+.2f ms | %+.2f ms |
        %s
        %s

        Per-stage counts for this run's measured windows (deltas, not cumulative):
        miss %s; hit %s.

        Sanity: %s. Attempts: direct (%s); miss (%s); no-cache (%s); hit (%s).
        Statuses: direct %s, miss %s, no-cache %s, hit %s.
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
                ms(gwMiss.latencies(), 99.9), gwMiss.latencies().getMaxValue() / 1000.0,
                composition(gwMiss.cacheHeaders()), composition(gwMiss.semanticHeaders()),
                noCacheRow(gwNoCache),
                hitRow(gwHit),
                ms(gwMiss.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwMiss.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwMiss.latencies(), 99.9) - ms(direct.latencies(), 99.9),
                noCacheDeltaRow(gwNoCache, direct),
                hitDeltaRow(gwHit, direct),
                stages(gwMiss), gwHit == null ? "n/a (cache off)" : stages(gwHit),
                pass ? "PASS" : "FAIL",
                direct.attempts(), gwMiss.attempts(),
                gwNoCache == null ? "not run" : gwNoCache.attempts().toString(),
                gwHit == null ? "not run (cache off)" : gwHit.attempts().toString(),
                direct.statuses(), gwMiss.statuses(),
                gwNoCache == null ? "not run" : gwNoCache.statuses().toString(),
                gwHit == null ? "n/a (cache off)" : gwHit.statuses().toString());
        Files.writeString(BENCHMARKS_MD, md, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended to " + BENCHMARKS_MD);
    }

    /**
     * Which features this arm actually ran with, read from the SAME env the launcher set them
     * from. Derived, never typed: the old block hardcoded "auth ON ... rate limiting ON", which was
     * true the day it was written and silently wrong for any arm that turned something off.
     */
    static String configurationLine() {
        return "gc=" + env("GC", "g1")
                + ", heap=" + env("HEAP_MIN", "256m") + "-" + env("HEAP_MAX", "512m")
                + ", auth=" + env("AUTH_ENABLED", "true")
                + " (key sent: " + SEND_AUTH + ")"
                + ", limits+budgets=" + env("REDIS_ENABLED", "true")
                + ", guardrails=" + env("GUARDRAILS_ENABLED", "true")
                + ", cache=" + env("CACHE_ENABLED", "true")
                + ", otel=" + env("OTEL_ENABLED", "true")
                + ", embedder=" + env("CACHE_EMBEDDER", "hashing")
                + ", request_temperature=0.0"
                + ", bench_token_encoding=" + env("BENCH_TOKEN_ENCODING", "unspecified");
    }

    static String flagLine() {
        return configurationLine() + ", gates=2xx>=" + OK_PER_MILLE + "/1000 miss>=" + MISS_PER_CENT + "% bypass>="
                + BYPASS_PER_CENT + "% hit>=" + HIT_PER_CENT + "%";
    }

    /**
     * One CSV row per arm, appended under load-test/results/.
     *
     * <p>THE MARKDOWN MUST NEVER BE THE ONLY RECORD OF A NUMBER. A block in a document is read by
     * people and by nothing else; charts, regressions and the feature-cost table all need the
     * values as data. The header is written once, on creation, so appending arms across days
     * produces one table rather than a pile of fragments.
     */
    static void writeCsv(Leg direct, Leg gwMiss, Leg gwNoCache, Leg gwHit, boolean pass, String sha,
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
                + "stages_miss,stages_hit,"
                // September 2026 review, F06/F07: the population by outcome per leg, the cache
                // composition per leg and the no-cache leg, so the evidence a gate reads is the
                // evidence the CSV records - not a console log. latency_basis says what the
                // percentiles are conditioned on.
                + "nocache_samples,nocache_p50_ms,nocache_p99_ms,nocache_p999_ms,nocache_max_ms,"
                + "overhead_nocache_p50_ms,overhead_nocache_p99_ms,overhead_nocache_p999_ms,"
                + attemptHeader("direct") + attemptHeader("miss") + attemptHeader("nocache") + attemptHeader("hit")
                + "miss_x_cache,miss_x_cache_semantic,nocache_x_cache,nocache_x_cache_semantic,"
                + "hit_x_cache,hit_x_cache_semantic,latency_basis\n";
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
                q(stages(gwMiss)), q(gwHit == null ? "" : stages(gwHit)),
                gwNoCache == null ? emptyLegCells() : legCells(gwNoCache),
                gwNoCache == null ? "" : delta(gwNoCache, direct, 50),
                gwNoCache == null ? "" : delta(gwNoCache, direct, 99),
                gwNoCache == null ? "" : delta(gwNoCache, direct, 99.9),
                attemptCells(direct), attemptCells(gwMiss), attemptCells(gwNoCache), attemptCells(gwHit),
                q(composition(gwMiss.cacheHeaders())), q(composition(gwMiss.semanticHeaders())),
                q(gwNoCache == null ? "" : composition(gwNoCache.cacheHeaders())),
                q(gwNoCache == null ? "" : composition(gwNoCache.semanticHeaders())),
                q(gwHit == null ? "" : composition(gwHit.cacheHeaders())),
                q(gwHit == null ? "" : composition(gwHit.semanticHeaders())),
                q(LATENCY_BASIS)) + "\n";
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

    /** What every percentile in this file is conditioned on; written into the CSV, not implied. */
    static final String LATENCY_BASIS =
            "completed responses only; timeouts censored at the 10 s client timeout and counted in *_timed_out";

    /** The seven attempt columns for one leg. */
    private static String attemptHeader(String leg) {
        return leg + "_offered," + leg + "_started," + leg + "_completed," + leg + "_2xx,"
                + leg + "_timed_out," + leg + "_transport_failed," + leg + "_outstanding,";
    }

    private static String attemptCells(Leg leg) {
        if (leg == null) {
            return ",,,,,,";
        }
        Attempts a = leg.attempts();
        return String.join(",", String.valueOf(a.offered()), String.valueOf(a.started()),
                String.valueOf(a.completed()), String.valueOf(statusCount(leg, true)),
                String.valueOf(a.timedOut()), String.valueOf(a.transportFailed()),
                String.valueOf(a.outstanding()));
    }

    /** The hit leg's table row, or a row that says plainly why there is not one. */
    private static String hitRow(Leg gwHit) {
        if (gwHit == null) {
            return "| gateway, cache HIT | n/a | n/a | n/a | n/a | n/a | cache off on this arm | n/a |";
        }
        return "| gateway, cache HIT | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | %s | %s |".formatted(
                gwHit.sent(), ms(gwHit.latencies(), 50), ms(gwHit.latencies(), 99),
                ms(gwHit.latencies(), 99.9), gwHit.latencies().getMaxValue() / 1000.0,
                composition(gwHit.cacheHeaders()), composition(gwHit.semanticHeaders()));
    }

    private static String noCacheRow(Leg gwNoCache) {
        if (gwNoCache == null) {
            return "| gateway, no-cache (bypassed) | n/a | n/a | n/a | n/a | n/a | not run | n/a |";
        }
        return "| gateway, no-cache (bypassed) | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | %s | %s |".formatted(
                gwNoCache.sent(), ms(gwNoCache.latencies(), 50), ms(gwNoCache.latencies(), 99),
                ms(gwNoCache.latencies(), 99.9), gwNoCache.latencies().getMaxValue() / 1000.0,
                composition(gwNoCache.cacheHeaders()), composition(gwNoCache.semanticHeaders()));
    }

    private static String noCacheDeltaRow(Leg gwNoCache, Leg direct) {
        if (gwNoCache == null) {
            return "| no-cache (bypass + provider hop) | n/a | n/a | n/a |";
        }
        return "| no-cache (bypass + provider hop) | %+.2f ms | %+.2f ms | %+.2f ms |".formatted(
                ms(gwNoCache.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwNoCache.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwNoCache.latencies(), 99.9) - ms(direct.latencies(), 99.9));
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
