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
 * The ISOLATED GATEWAY-OVERHEAD benchmark — the number for docs/benchmarks.md and the
 * "overhead p99" launch question. The v0.3.0 soak measured end-to-end latency against a stub
 * injecting ~250 ms lognormal provider latency: correct for the leak test, useless as an overhead
 * number (p99 dominated by simulated upstream). This scenario removes the provider from the
 * equation:
 *
 * <ol>
 *   <li><b>direct</b> — the harness calls a ZERO-DELAY WireMock mapping directly at the target
 *       RPS. This is the floor: loopback HTTP + WireMock + the harness's own client overhead.</li>
 *   <li><b>gateway (miss)</b> — the same requests through the FULL gateway path (auth →
 *       guardrails → cache miss+store → rate-limit admit → the same zero-delay provider →
 *       reconcile), served by a row-backed provider pointing at the instant mapping.</li>
 *   <li><b>gateway (cache hit)</b> — a small fixed prompt set, pre-populated, so the cache serves
 *       every measured request: no provider hop at all — the "cached responses add ~X ms" number.</li>
 * </ol>
 *
 * <b>Overhead = gateway − direct, per percentile, from the HdrHistograms.</b> Percentiles are
 * never averaged; both distributions are reported and the delta is the percentile-wise difference
 * (overhead p99 := gwP99 − directP99), stated as such in the doc.
 *
 * <p>Same box, same RPS, back-to-back legs, warmup discarded per leg. Flag-realistic: auth on,
 * budgets on, cache on (hashing embedder), rate limiting on — the honest product number, not a
 * flags-off best case. Sanity gates (≥99.9% 2xx per leg; hit leg ≥95% X-Cache hits) fail the run
 * loudly rather than record garbage.
 *
 * <p>HTTP-only, own pom, never in the default suite — like every scenario here.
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

    record Leg(String name, Histogram latencies, Map<Integer, AtomicLong> statuses,
               Map<String, AtomicLong> cacheHeaders, long sent) { }

    public static void main(String[] args) throws Exception {
        log("overhead config: RPS=%d warmup=%ds measure=%dmin hitSet=%d gateway=%s"
                .formatted(RPS, WARMUP_SEC, MEASURE_MIN, HIT_SET, GATEWAY_A));
        SoakScenario.waitForHealth(GATEWAY_A);
        SoakScenario.ensureSetup();
        setUpBenchProvider();

        // Back-to-back legs, identical load shape. Direct first (the floor), then the gateway
        // paths — same box state progression for all three.
        Leg direct = runLeg("direct (WireMock, no gateway)", OverheadScenario::directRequest);
        Leg gwMiss = runLeg("gateway (full path, cache MISS)", OverheadScenario::gatewayMissRequest);
        populateHitSet();
        Leg gwHit = runLeg("gateway (cache HIT)", OverheadScenario::gatewayHitRequest);

        boolean pass = sane(direct) & sane(gwMiss) & saneHits(gwHit);
        report(direct, gwMiss, gwHit, pass);
        System.exit(pass ? 0 : 1);
    }

    // ── the three request shapes ──────────────────────────────────────────────

    /** Direct-to-stub: same body, same client, no gateway — the floor the deltas subtract. */
    static HttpRequest directRequest(long n) {
        return HttpRequest.newBuilder(URI.create(INSTANT_DIRECT))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body("bench-model", uniquePrompt(n))))
                .build();
    }

    /** Full gateway path, unique prompts → every request is a cache MISS + store. */
    static HttpRequest gatewayMissRequest(long n) {
        return HttpRequest.newBuilder(URI.create(GATEWAY_CHAT))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + SoakScenario.apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body("bench-model", uniquePrompt(n))))
                .build();
    }

    /** The fixed prompt set, pre-populated → every measured request served from cache. */
    static HttpRequest gatewayHitRequest(long n) {
        return HttpRequest.newBuilder(URI.create(GATEWAY_CHAT))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + SoakScenario.apiKey)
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

    // ── one measured leg: open-loop ticker, warmup discarded, own histogram ──

    static Leg runLeg(String name, LongFunction<HttpRequest> requestFor) throws Exception {
        log("── leg: %s — warmup %ds (discarded), measure %d min @ %d RPS ──"
                .formatted(name, WARMUP_SEC, MEASURE_MIN, RPS));
        Histogram latencies = new Histogram(TimeUnit.MINUTES.toMicros(1), 3);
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
        recording[0] = true;
        Thread.sleep(Duration.ofMinutes(MEASURE_MIN));
        ticker.shutdownNow();
        long deadline = System.currentTimeMillis() + 30_000;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(100);
        vthreads.shutdownNow();

        Histogram copy;
        synchronized (latencies) { copy = latencies.copy(); }
        log("%s: %d samples · p50=%.2fms p99=%.2fms p99.9=%.2fms max=%.2fms · statuses=%s · X-Cache=%s"
                .formatted(name, copy.getTotalCount(),
                        ms(copy, 50), ms(copy, 99), ms(copy, 99.9), copy.getMaxValue() / 1000.0,
                        statuses, cacheHeaders));
        return new Leg(name, copy, statuses, cacheHeaders, copy.getTotalCount());
    }

    static double ms(Histogram h, double pct) {
        return h.getValueAtPercentile(pct) / 1000.0;
    }

    // ── setup ────────────────────────────────────────────────────────────────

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
                Map.entry("routing_patterns", List.of("^bench-")),
                Map.entry("enabled", true)), 201);
        Thread.sleep(1_500);

        HttpResponse<String> smoke = HTTP.send(gatewayMissRequest(-1), HttpResponse.BodyHandlers.ofString());
        // Assert CONTENT, not just status: a router fallback also returns 200 (it did — the h2c
        // RST_STREAM bug hid behind exactly that), but only the instant mapping says this.
        if (smoke.statusCode() != 200 || !smoke.body().contains("Instant answer")) {
            throw new IllegalStateException("bench smoke did not come from the instant stub — "
                    + "status " + smoke.statusCode() + ", body: " + smoke.body());
        }
        log("bench-instant row live — smoke 200 with instant-stub content");
    }

    /** One pass over the fixed prompt set so the HIT leg starts from a populated cache. */
    static void populateHitSet() throws Exception {
        for (int i = 0; i < HIT_SET; i++) {
            HTTP.send(gatewayHitRequest(i), HttpResponse.BodyHandlers.ofString());
        }
        Thread.sleep(1_000);   // async cache stores settle
        log("hit set populated (%d prompts)".formatted(HIT_SET));
    }

    // ── sanity gates ─────────────────────────────────────────────────────────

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

    // ── report ───────────────────────────────────────────────────────────────

    static void report(Leg direct, Leg gwMiss, Leg gwHit, boolean pass) throws Exception {
        String sha = "";
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start();
            sha = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) { }
        String cpu = "";
        try {
            Process p = new ProcessBuilder("sysctl", "-n", "machdep.cpu.brand_string").start();
            cpu = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) { }

        log("──────────── OVERHEAD RESULT ────────────");
        log("overhead (gateway MISS − direct): p50 %+.2fms · p99 %+.2fms · p99.9 %+.2fms".formatted(
                ms(gwMiss.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwMiss.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwMiss.latencies(), 99.9) - ms(direct.latencies(), 99.9)));
        log("overhead (gateway HIT − direct):  p50 %+.2fms · p99 %+.2fms · p99.9 %+.2fms".formatted(
                ms(gwHit.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwHit.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwHit.latencies(), 99.9) - ms(direct.latencies(), 99.9)));
        log("VERDICT: " + (pass ? "PASS (sanity gates met)" : "FAIL (sanity gates)"));

        String md = """

        ## Run · %s

        | | |
        |---|---|
        | gateway commit | `%s` |
        | host | %s · %s · %d cores · harness JVM %s |
        | gateway JVMs | Java 21 · `-Xmx512m -Xms256m` · single instance targeted (%s) |
        | provider stub | WireMock `/instant/...` — ZERO injected delay (in Docker/Colima on this host) |
        | load | open-loop %d RPS · %d s warmup discarded · %d min measured per leg · back-to-back legs |
        | flags | auth ON (bearer key) · budgets ON (ledger) · cache ON (hashing embedder) · rate limiting ON |
        | serving path | row-backed provider (registry Phase 2 dynamic adapter), no quirks |

        | leg | samples | p50 | p99 | p99.9 | max | X-Cache |
        |---|---|---|---|---|---|---|
        | direct (no gateway) | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | — |
        | gateway · cache MISS | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | %s |
        | gateway · cache HIT | %d | %.2f ms | %.2f ms | %.2f ms | %.2f ms | %s |

        **Overhead (percentile-wise delta, gateway − direct):**

        | path | p50 | p99 | p99.9 |
        |---|---|---|---|
        | full path (miss + provider hop) | %+.2f ms | %+.2f ms | %+.2f ms |
        | cache hit (no provider hop) | %+.2f ms | %+.2f ms | %+.2f ms |

        Sanity: %s. Statuses — direct %s · miss %s · hit %s.
        """.formatted(
                Instant.now(), sha,
                System.getProperty("os.name") + " " + System.getProperty("os.version"), cpu,
                Runtime.getRuntime().availableProcessors(), System.getProperty("java.version"),
                GATEWAY_A,
                RPS, WARMUP_SEC, MEASURE_MIN,
                direct.sent(), ms(direct.latencies(), 50), ms(direct.latencies(), 99),
                ms(direct.latencies(), 99.9), direct.latencies().getMaxValue() / 1000.0,
                gwMiss.sent(), ms(gwMiss.latencies(), 50), ms(gwMiss.latencies(), 99),
                ms(gwMiss.latencies(), 99.9), gwMiss.latencies().getMaxValue() / 1000.0, gwMiss.cacheHeaders(),
                gwHit.sent(), ms(gwHit.latencies(), 50), ms(gwHit.latencies(), 99),
                ms(gwHit.latencies(), 99.9), gwHit.latencies().getMaxValue() / 1000.0, gwHit.cacheHeaders(),
                ms(gwMiss.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwMiss.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwMiss.latencies(), 99.9) - ms(direct.latencies(), 99.9),
                ms(gwHit.latencies(), 50) - ms(direct.latencies(), 50),
                ms(gwHit.latencies(), 99) - ms(direct.latencies(), 99),
                ms(gwHit.latencies(), 99.9) - ms(direct.latencies(), 99.9),
                pass ? "PASS" : "FAIL",
                direct.statuses(), gwMiss.statuses(), gwHit.statuses());
        Files.writeString(BENCHMARKS_MD, md, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended to " + BENCHMARKS_MD);
    }

    private OverheadScenario() { }
}
