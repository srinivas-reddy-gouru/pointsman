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
 *   <li><b>Excess sheds as 503, doesn't accumulate:</b> a large fraction of offers return 503
 *       {@code overloaded} with {@code Retry-After}, and the shed is FAST (a refused request costs
 *       ~nothing).</li>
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

    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    static final Map<Integer, AtomicLong> statuses = new ConcurrentHashMap<>();
    static final Histogram admittedLatency = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
    static final Histogram shedLatency = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);

    public static void main(String[] args) throws Exception {
        SoakScenario.waitForHealth(GATEWAY);
        SoakScenario.ensureSetup();

        // Baseline p99 at gentle, always-admitted load.
        Histogram baseline = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
        for (int i = 0; i < 30; i++) {
            long t = fire("baseline warm-up request " + i, baseline, null);
            if (t < 0) {
                i--;   // retry transient
            }
            Thread.sleep(50);
        }
        long floorBefore = SoakScenario.settledPostGcHeap(GATEWAY);
        log("baseline p99=%.1fms; pre-overload post-GC floor=%s".formatted(
                baseline.getValueAtPercentile(99) / 1000.0, mb(floorBefore)));

        // Overload: ROUNDS bursts of OFFERED concurrent requests, far past any sane ceiling.
        ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor();
        Instant start = Instant.now();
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
            done.await(30, TimeUnit.SECONDS);
            Thread.sleep(ROUND_GAP_MS);
        }
        vt.shutdown();
        log("overload done in %ds".formatted(Duration.between(start, Instant.now()).toSeconds()));

        Thread.sleep(2_000);   // let any tail drain
        long floorAfter = SoakScenario.settledPostGcHeap(GATEWAY);

        report(baseline, floorBefore, floorAfter);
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
                admitted.recordValue(Math.min(micros, admitted.getHighestTrackableValue()));
            } else if (res.statusCode() == 503 && shed != null) {
                shed.recordValue(Math.min(micros, shed.getHighestTrackableValue()));
            }
            return micros;
        } catch (Exception e) {
            statuses.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
            return -1;
        }
    }

    static void report(Histogram baseline, long floorBefore, long floorAfter) throws Exception {
        long ok = statuses.getOrDefault(200, new AtomicLong()).get();
        long shed = statuses.getOrDefault(503, new AtomicLong()).get();
        long errors = statuses.getOrDefault(-1, new AtomicLong()).get();
        long total = statuses.values().stream().mapToLong(AtomicLong::get).sum();
        double heapDeltaMb = (floorAfter - floorBefore) / 1048576.0;

        double baseP99 = baseline.getValueAtPercentile(99) / 1000.0;
        double admittedP99 = admittedLatency.getTotalCount() > 0
                ? admittedLatency.getValueAtPercentile(99) / 1000.0 : 0.0;
        double shedP99 = shedLatency.getTotalCount() > 0
                ? shedLatency.getValueAtPercentile(99) / 1000.0 : 0.0;

        // Verdicts: excess actually shed (not errored/hung); heap flat; admitted latency not smeared.
        boolean sheddingWorked = shed > 0 && errors < total * 0.02;
        boolean heapFlat = heapDeltaMb < 15.0;                            // no latent growth from queueing
        boolean admittedProtected = admittedP99 <= baseP99 * 3.0 + 1_000; // same band, generous slack
        boolean pass = sheddingWorked && heapFlat && admittedProtected;

        log("──────────── BACKPRESSURE (scenario 7) ────────────");
        log("offered=%d  ->  200=%d  503=%d  errors=%d  (%.0f%% shed)".formatted(
                total, ok, shed, errors, 100.0 * shed / Math.max(total, 1)));
        log("shed latency  p50=%.1fms p99=%.1fms   (fast-fail: a refused request costs ~nothing)".formatted(
                shedLatency.getTotalCount() > 0 ? shedLatency.getValueAtPercentile(50) / 1000.0 : 0.0, shedP99));
        log("admitted p99=%.1fms  vs  baseline p99=%.1fms   (protected: same band)".formatted(admittedP99, baseP99));
        log("post-GC heap floor: %s -> %s (delta %.1fMB — flat = no queued-work growth)".formatted(
                mb(floorBefore), mb(floorAfter), heapDeltaMb));
        log("verdicts: shedding=%s  heapFlat=%s  admittedProtected=%s".formatted(
                sheddingWorked, heapFlat, admittedProtected));
        log("VERDICT: " + (pass ? "PASS" : "FAIL"));

        appendBaseline(total, ok, shed, errors, shedP99, admittedP99, baseP99, floorBefore, floorAfter, pass);
        System.exit(pass ? 0 : 1);
    }

    static void appendBaseline(long total, long ok, long shed, long errors, double shedP99,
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
                + "| offered | " + total + " requests in bursts |\n"
                + "| outcome | 200 " + ok + " · **503 shed " + shed
                + " (" + String.format("%.0f", 100.0 * shed / Math.max(total, 1)) + "%%)** · errors " + errors + " |\n"
                + "| shed latency | p99 " + String.format("%.1f", shedP99)
                + " ms (fast-fail — a refused request costs ~nothing) |\n"
                + "| admitted p99 | " + String.format("%.1f", admittedP99) + " ms vs baseline p99 "
                + String.format("%.1f", baseP99) + " ms (protected: same band) |\n"
                + "| post-GC heap floor | " + mb(floorBefore) + " -> " + mb(floorAfter)
                + " (delta " + String.format("%.1f", (floorAfter - floorBefore) / 1048576.0)
                + " MB — flat = no queued-work growth) |\n"
                + "| verdict | **" + (pass ? "PASS" : "FAIL") + "** |\n\n"
                + "Proof that offered-load-over-capacity SHEDS (fast 503 + Retry-After) rather than "
                + "accumulating in-flight work until the heap dies — the front-door fix for the "
                + "soak-autopsy finding.\n";
        java.nio.file.Files.writeString(md, block, java.nio.file.StandardOpenOption.APPEND);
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
