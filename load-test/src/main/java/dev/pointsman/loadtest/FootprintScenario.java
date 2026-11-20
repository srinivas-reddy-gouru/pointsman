package dev.pointsman.loadtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static dev.pointsman.loadtest.SoakScenario.GATEWAY_A;
import static dev.pointsman.loadtest.SoakScenario.env;
import static dev.pointsman.loadtest.SoakScenario.log;

/**
 * What the gateway JVM actually COSTS, at a given heap and a given embedder.
 *
 * <p>This exists because {@link OverheadScenario} answers a latency question and pays for three
 * legs to do it, two of which tell a memory question nothing: the direct leg never enters the
 * gateway at all. Sizing needs several heap points under the same configuration, and paying 18
 * minutes per point to get one number is how a sizing model ends up resting on a single
 * measurement - which is exactly the weakness this scenario was built to remove.
 *
 * <p>Two captures per run, because they answer different questions:
 *
 * <ul>
 *   <li><b>boot</b>: taken once health is UP and before any load. The MiniLM model is loaded
 *       EAGERLY at bean construction ({@code MiniLmTextEmbedder}'s javadoc, and the boot wait in
 *       run-gateways.sh does not return until health passes), so the ONNX arena is already
 *       resident here. The download, when the artifact is not yet cached, also happens inside this
 *       window - so it is outside every measured number below, and shows up only as a longer boot.</li>
 *   <li><b>loaded</b>: after a fixed count of cache-MISS requests through the full path.</li>
 * </ul>
 *
 * <p><b>The residual is NOT "unaccounted memory", and the measurements are what proved it.</b> The
 * two sides count different things: NMT committed is what the JVM asked the OS for, physical
 * footprint is what is actually backed. A JVM commits pages it never touches, so committed can
 * exceed footprint - measured here at 1193 MB committed against a 1024 MB peak footprint - and the
 * subtraction then goes negative without anything being wrong. Pulling the other way, the ONNX
 * Runtime arena is allocated OUTSIDE the JVM and appears under no NMT category, so it raises
 * footprint without raising committed. The residual mixes those two opposite effects and cannot
 * separate them.
 *
 * <p>The instrument that DOES work is a controlled difference: run the same heap and collector with
 * {@code CACHE_EMBEDDER=minilm} and again with {@code hashing}, and take the delta in physical
 * footprint. Everything else is held constant, so what is left is the model plus its native
 * runtime. The residual column stays because it is cheap and occasionally suggestive, but it is a
 * diagnostic, not a measurement.
 *
 * <p>HTTP-only, own pom, never in the default suite.
 */
public final class FootprintScenario {

    public static void main(String[] args) throws Exception {
        String arm = RunFacts.ARM;
        log("footprint: arm=%s gateway=%s".formatted(arm, GATEWAY_A));
        SoakScenario.waitForHealth(GATEWAY_A);
        SoakScenario.ensureSetup();
        OverheadScenario.setUpBenchProvider();

        Map<String, String> atBoot = capture("boot");
        // One leg only, and the MISS leg: it is the one that exercises the whole path, including
        // an embed per request when the embedder is real.
        OverheadScenario.Leg miss = OverheadScenario.runLeg(
                "gateway (full path, cache MISS)", OverheadScenario::gatewayMissRequest);
        Map<String, String> atLoad = capture("loaded");

        boolean pass = OverheadScenario.sane(miss)
                & OverheadScenario.saneMisses(miss, OverheadScenario.CACHE_ON);
        report(arm, miss, atBoot, atLoad, pass);
        log("VERDICT: " + (pass ? "PASS" : "FAIL"));
        System.exit(pass ? 0 : 1);
    }

    /** Footprint and NMT for the LARGEST gateway JVM, both read from the same process. */
    private static Map<String, String> capture(String phase) {
        Map<String, String> row = new LinkedHashMap<>();
        long best = -1;
        Map<String, Long> nmt = Map.of();
        for (long pid : RunFacts.gatewayPids()) {
            long peak = RunFacts.bestPeakMb(pid);
            if (peak > best) {
                best = peak;
                nmt = RunFacts.nativeMemoryCommittedKb(pid);
            }
        }
        Long totalKb = nmt.get("Total");
        Long heapKb = nmt.get("Java Heap");
        Long gcKb = nmt.get("GC");
        row.put("phase", phase);
        row.put("peak_mb", String.valueOf(best));
        row.put("peak_source", RunFacts.peakSource());
        row.put("nmt_total_mb", totalKb == null ? "-1" : String.valueOf(totalKb / 1024));
        row.put("heap_committed_mb", heapKb == null ? "-1" : String.valueOf(heapKb / 1024));
        row.put("gc_committed_mb", gcKb == null ? "-1" : String.valueOf(gcKb / 1024));
        row.put("nonheap_committed_mb",
                (totalKb == null || heapKb == null) ? "-1" : String.valueOf((totalKb - heapKb) / 1024));
        // What the JVM does not account for. With a real embedder this is where the ONNX arena
        // lives; with the hashing embedder there is no arena and this is allocator and mapped-file
        // retention only. Negative means the peak reading cannot support the subtraction, which is
        // a fact about the host, not about the JVM.
        row.put("residual_mb",
                (totalKb == null || best < 0) ? "n/a" : String.valueOf(best - (totalKb / 1024)));
        row.put("nmt_committed_kb", RunFacts.nativeMemorySummary(nmt));
        return row;
    }

    private static void report(String arm, OverheadScenario.Leg miss,
                              Map<String, String> atBoot, Map<String, String> atLoad, boolean pass) throws Exception {
        for (Map<String, String> row : java.util.List.of(atBoot, atLoad)) {
            log("[%s] peak %s MB (%s), nmt total %s MB = heap %s + nonheap %s (GC %s), residual %s MB"
                    .formatted(row.get("phase"), row.get("peak_mb"), row.get("peak_source"),
                            row.get("nmt_total_mb"), row.get("heap_committed_mb"),
                            row.get("nonheap_committed_mb"), row.get("gc_committed_mb"),
                            row.get("residual_mb")));
            log("[%s] %s".formatted(row.get("phase"), row.get("nmt_committed_kb")));
        }

        Path dir = Path.of(env("RESULTS_DIR", "results"));
        Files.createDirectories(dir);
        Path csv = dir.resolve("footprint.csv");
        String header = "timestamp,arm,commit,embedder,gc,xmx,xms,requests,phase,peak_mb,"
                + "peak_source,nmt_total_mb,heap_committed_mb,gc_committed_mb,"
                + "nonheap_committed_mb,residual_mb,nmt_committed_kb,pass,statuses,x_cache,x_cache_semantic\n";
        if (!Files.exists(csv)) {
            Files.writeString(csv, header, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        StringBuilder rows = new StringBuilder();
        for (Map<String, String> row : java.util.List.of(atBoot, atLoad)) {
            rows.append("%s,%s,%s,%s,%s,%s,%s,%d,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s%n".formatted(
                    Instant.now(), q(arm), RunFacts.gitSha(),
                    env("CACHE_EMBEDDER", "hashing"), env("GC", "g1"),
                    env("HEAP_MAX", "512m"), env("HEAP_MIN", "256m"), miss.sent(),
                    row.get("phase"), row.get("peak_mb"), q(row.get("peak_source")),
                    row.get("nmt_total_mb"), row.get("heap_committed_mb"),
                    row.get("gc_committed_mb"), row.get("nonheap_committed_mb"),
                    row.get("residual_mb"), q(row.get("nmt_committed_kb")), pass ? "PASS" : "FAIL",
                    q(miss.statuses().toString()), q(OverheadScenario.composition(miss.cacheHeaders())),
                    q(OverheadScenario.composition(miss.semanticHeaders()))));
        }
        Files.writeString(csv, rows.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended two rows to " + csv);
    }

    private static String q(String s) {
        return "\"" + (s == null ? "" : s.replace("\"", "\"\"")) + "\"";
    }

    private FootprintScenario() { }
}
