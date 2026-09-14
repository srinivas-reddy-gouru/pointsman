package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.HdrHistogram.Histogram;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Load-test scenario 7 — the intake backpressure proof. Drives ONE gateway FAR past its intake
 * ceiling and asserts the three properties that distinguish "sheds" from "collapses":
 *
 * <ol>
 *   <li><b>Excess sheds as 503, doesn't accumulate:</b> excess offers return 503
 *       {@code overloaded} with {@code Retry-After}, and the shed p99 meets the configured acceptance threshold.</li>
 *   <li><b>Heap stays flat:</b> the post-GC floor after the overload matches the floor before it —
 *       no latent growth from queued in-flight work (the collapse signature the fix removes).</li>
 *   <li><b>Admitted requests keep their latency:</b> the p99 of the 200s under overload stays in the
 *       same band as an unloaded baseline — backpressure protects the admitted, it doesn't smear
 *       everyone (a silent queue is exactly what produces coordinated-omission latency).</li>
 * </ol>
 *
 * Run against a gateway started with a SMALL {@code pointsman.intake.max-in-flight} (run-gateways.sh
 * INTAKE_MAX; target :8080). HTTP-only, no gateway test hooks.
 */
public final class BackpressureScenario {

    static final String GATEWAY   = SoakScenario.env("GATEWAY_A", "http://localhost:8080");
    static final int    OFFERED   = Integer.parseInt(SoakScenario.env("BP_OFFERED", "200"));
    static final int    ROUNDS    = Integer.parseInt(SoakScenario.env("BP_ROUNDS", "40"));
    static final long   ROUND_GAP_MS = Long.parseLong(SoakScenario.env("BP_ROUND_GAP_MS", "300"));

    /** Workload acceptance threshold, not a gateway runtime setting. */
    static final double MAX_SHED_P99_MS = Double.parseDouble(SoakScenario.env("BP_MAX_SHED_P99_MS", "100"));

    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    static final Map<Integer, AtomicLong> statuses = new ConcurrentHashMap<>();
    static final AtomicLong verifiedSheds = new AtomicLong();
    static final Histogram admittedLatency = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
    static final Histogram shedLatency = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);

    public static void main(String[] args) throws Exception {
        if (!Double.isFinite(MAX_SHED_P99_MS) || MAX_SHED_P99_MS <= 0) {
            throw new IllegalArgumentException("BP_MAX_SHED_P99_MS must be finite and positive");
        }
        SoakScenario.waitForHealth(GATEWAY);
        SoakScenario.ensureSetup();

        // Baseline p99 at gentle, always-admitted load.
        Histogram baseline = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
        for (int i = 0; i < 30; i++) {
            long t = fire("baseline warm-up request " + i, baseline, null);
            if (t < 0 || baseline.getTotalCount() != i + 1) {
                throw new IllegalStateException("Baseline request did not complete with HTTP 200");
            }
            Thread.sleep(50);
        }
        long floorBefore = SoakScenario.settledPostGcHeap(GATEWAY);
        log("baseline p99=%.1fms; pre-overload post-GC floor=%s".formatted(
                baseline.getValueAtPercentile(99) / 1000.0, mb(floorBefore)));

        statuses.clear();
        verifiedSheds.set(0);
        // Overload: ROUNDS bursts of OFFERED concurrent requests, far past any sane ceiling.
        ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor();
        Instant start = Instant.now();
        boolean roundsDrained = true;
        for (int round = 0; round < ROUNDS; round++) {
            CountDownLatch done = new CountDownLatch(OFFERED);
            for (int i = 0; i < OFFERED; i++) {
                final int id = round * OFFERED + i;
                vt.submit(() -> {
                    try {
                        fire("overload request " + id, admittedLatency, shedLatency);
                    } finally {
                        done.countDown();
                    }
                });
            }
            roundsDrained &= done.await(30, TimeUnit.SECONDS);
            Thread.sleep(ROUND_GAP_MS);
        }
        vt.shutdown();
        boolean drained = vt.awaitTermination(30, TimeUnit.SECONDS) && roundsDrained;
        if (!drained) vt.shutdownNow();
        log("overload done in %ds".formatted(Duration.between(start, Instant.now()).toSeconds()));

        Thread.sleep(2_000);   // let any tail drain
        long floorAfter = SoakScenario.settledPostGcHeap(GATEWAY);

        report(baseline, floorBefore, floorAfter, drained);
    }

    /** One request; records into the admitted or shed histogram by status. Returns latency µs, or -1. */
    static long fire(String content, Histogram admitted, Histogram shed) {
        String body;
        try {
            body = JSON.writeValueAsString(Map.of("model", "gpt-load",
                    "messages", List.of(Map.of("role", "user", "content", content))));
        } catch (Exception e) {
            return -1;
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(GATEWAY + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + SoakScenario.apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        long t0 = System.nanoTime();
        try {
            HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            long micros = (System.nanoTime() - t0) / 1_000;
            statuses.computeIfAbsent(res.statusCode(), k -> new AtomicLong()).incrementAndGet();
            if (res.statusCode() == 200 && admitted != null) {
                recordLatency(admitted, micros);
            } else if (res.statusCode() == 503 && shed != null) {
                recordLatency(shed, micros);
                if (isIntakeShed(res.statusCode(), res.headers().firstValue("Retry-After").orElse(""),
                        res.body())) verifiedSheds.incrementAndGet();
            }
            return micros;
        } catch (Exception e) {
            statuses.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
            return -1;
        }
    }

    static void recordLatency(Histogram histogram, long micros) {
        synchronized (histogram) {
            histogram.recordValue(Math.min(micros, histogram.getHighestTrackableValue()));
        }
    }

    static boolean isIntakeShed(int status, String retryAfter, String body) {
        if (status != 503) return false;
        try {
            return Long.parseLong(retryAfter) > 0
                    && "overloaded".equals(JSON.readTree(body).path("error").path("code").asText());
        } catch (Exception malformed) {
            return false;
        }
    }

    static boolean saneTraffic(long offered, long observed, long admitted, long verifiedShed,
                               boolean drained) {
        long unexpected = observed - admitted - verifiedShed;
        return drained && offered > 0 && observed == offered && admitted > 0 && verifiedShed > 0
                // A provider/transport error can alter breaker or cooldown state after this burst.
                // It must fail this bounded stability proof instead of becoming the next cycle's
                // unexplained baseline failure.
                && unexpected == 0;
    }

    static void report(Histogram baseline, long floorBefore, long floorAfter, boolean drained) throws Exception {
        long ok = statuses.getOrDefault(200, new AtomicLong()).get();
        long shed = statuses.getOrDefault(503, new AtomicLong()).get();
        long total = statuses.values().stream().mapToLong(AtomicLong::get).sum();
        long offered = (long) OFFERED * ROUNDS;
        long verifiedShed = verifiedSheds.get();
        long errors = total - ok - verifiedShed;
        Histogram admittedSnapshot;
        Histogram shedSnapshot;
        synchronized (admittedLatency) { admittedSnapshot = admittedLatency.copy(); }
        synchronized (shedLatency) { shedSnapshot = shedLatency.copy(); }
        double heapDeltaMb = (floorAfter - floorBefore) / 1048576.0;

        double baseP99 = baseline.getValueAtPercentile(99) / 1000.0;
        double admittedP99 = admittedSnapshot.getTotalCount() > 0
                ? admittedSnapshot.getValueAtPercentile(99) / 1000.0 : 0.0;
        double shedP99 = shedSnapshot.getTotalCount() > 0
                ? shedSnapshot.getValueAtPercentile(99) / 1000.0 : 0.0;

        // Verdicts: excess actually shed (not errored/hung); heap flat; admitted latency not smeared.
        boolean sheddingWorked = saneTraffic(offered, total, ok, verifiedShed, drained);
        boolean heapFlat = heapDeltaMb < 15.0;                            // no latent growth from queueing
        boolean admittedProtected = admittedP99 <= baseP99 * 3.0 + 1_000; // same band, generous slack
        boolean shedFast = verifiedShed > 0 && shedP99 <= MAX_SHED_P99_MS;
        boolean pass = sheddingWorked && shedFast && heapFlat && admittedProtected;

        log("──────────── BACKPRESSURE (scenario 7) ────────────");
        log("scheduled=%d observed=%d drained=%s verified intake refusals=%d statuses=%s"
                .formatted(offered, total, drained, verifiedShed, statuses));
        log("observed=%d  ->  200=%d  503=%d  errors=%d  (%.0f%% shed)".formatted(
                total, ok, shed, errors, 100.0 * shed / Math.max(total, 1)));
        log("shed latency  p50=%.1fms p99=%.1fms   (fast-fail: a refused request costs ~nothing)".formatted(
                shedSnapshot.getTotalCount() > 0 ? shedSnapshot.getValueAtPercentile(50) / 1000.0 : 0.0, shedP99));
        log("admitted p99=%.1fms  vs  baseline p99=%.1fms   (protected: same band)".formatted(admittedP99, baseP99));
        log("post-GC heap floor: %s -> %s (delta %.1fMB — flat = no queued-work growth)".formatted(
                mb(floorBefore), mb(floorAfter), heapDeltaMb));
        log("verdicts: shedding=%s shedFast=%s (p99 <= %.1fms) heapFlat=%s admittedProtected=%s".formatted(
                sheddingWorked, shedFast, MAX_SHED_P99_MS, heapFlat, admittedProtected));
        log("VERDICT: " + (pass ? "PASS" : "FAIL"));

        appendBaseline(offered, total, ok, shed, verifiedShed, drained, errors, shedP99, admittedP99, baseP99, floorBefore, floorAfter, pass);
        System.exit(pass ? 0 : 1);
    }

    static void appendBaseline(long offered, long total, long ok, long shed, long verifiedShed, boolean drained, long errors, double shedP99,
                               double admittedP99, double baseP99, long floorBefore, long floorAfter,
                               boolean pass) throws Exception {
        java.nio.file.Path md = java.nio.file.Path.of(SoakScenario.env("BASELINE_MD", "../docs/project/record/perf-baseline.md"));
        String sha = "";
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start();
            sha = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) {
            // best-effort provenance
        }
        String block = "\n## Scenario 7 — intake backpressure · " + Instant.now() + "\n\n"
                + "| | |\n|---|---|\n"
                + "| gateway commit | `" + sha + "` |\n"
                + "| intake ceiling | `pointsman.intake.max-in-flight` small · offered far past it |\n"
                + "| offered / observed | " + offered + " / " + total + " requests in bursts |\n"
                + "| verified intake refusals / drained | " + verifiedShed + " / " + drained + " |\n"
                + "| outcome | 200 " + ok + " · **503 shed " + shed
                + " (" + String.format("%.0f", 100.0 * shed / Math.max(total, 1)) + "%%)** · errors " + errors + " |\n"
                + "| shed latency | p99 " + String.format("%.1f", shedP99)
                + " ms; acceptance threshold " + MAX_SHED_P99_MS + " ms |\n"
                + "| admitted p99 | " + String.format("%.1f", admittedP99) + " ms vs baseline p99 "
                + String.format("%.1f", baseP99) + " ms (protected: same band) |\n"
                + "| post-GC heap floor | " + mb(floorBefore) + " -> " + mb(floorAfter)
                + " (delta " + String.format("%.1f", (floorAfter - floorBefore) / 1048576.0)
                + " MB — flat = no queued-work growth) |\n"
                + "| verdict | **" + (pass ? "PASS" : "FAIL") + "** |\n\n"
                + "This bounded run checks intake refusals, observed traffic and heap/latency gates; "
                + "it does not establish a long-term memory bound.\n";
        java.nio.file.Files.writeString(md, block, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        log("scenario 7 appended to " + md);
    }

    static String mb(long bytes) {
        return "%.1fMB".formatted(bytes / 1048576.0);
    }

    static void log(String m) {
        System.out.println("[bp " + Instant.now() + "] " + m);
    }

    private BackpressureScenario() {
    }
}
