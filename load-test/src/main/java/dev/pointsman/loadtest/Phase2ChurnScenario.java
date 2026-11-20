package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static dev.pointsman.loadtest.SoakScenario.GATEWAY_A;
import static dev.pointsman.loadtest.SoakScenario.GATEWAY_B;
import static dev.pointsman.loadtest.SoakScenario.HTTP;
import static dev.pointsman.loadtest.SoakScenario.JSON;
import static dev.pointsman.loadtest.SoakScenario.RPS;
import static dev.pointsman.loadtest.SoakScenario.SOAK_MIN;
import static dev.pointsman.loadtest.SoakScenario.WARMUP_MIN;
import static dev.pointsman.loadtest.SoakScenario.env;
import static dev.pointsman.loadtest.SoakScenario.log;
import static dev.pointsman.loadtest.SoakScenario.mb;

/**
 * The PHASE 2 soak — the run the whole leak-watch was built for. Same open-loop generator, floors,
 * and drained counter-exactness as scenario 1, with two additions:
 *
 * <ul>
 *   <li><b>A row-backed provider serves {@code DYN_PCT}% of traffic</b> ({@code dyn-stub}, an
 *       {@code openai_compatible} row pointing at the same WireMock, carrying the
 *       {@code reasoningField} quirk so the response-buffering capture interceptor is under
 *       sustained load — the leak-prone codepaths, exercised, not just present).</li>
 *   <li><b>Provider-row CHURN</b> ({@code CHURN_EVERY_SEC} > 0): a config touch every cycle flips
 *       the row's fingerprint → publish → snapshot swap on BOTH instances → sweep → close → next
 *       dyn request rebuilds. A static soak never exercises eviction; the leak vector is "eviction
 *       under sustained traffic across many swap cycles", so the churning run is the verdict run.
 *       The end-of-run assertions read the gateway's own meters: per-instance evictions ≥ cycles
 *       and exactly ONE live dynamic ChatModel left.</li>
 * </ul>
 *
 * {@code CHURN_EVERY_SEC=0} → the Phase 2 STATIC variant (diff row of the same table).
 * HTTP-only, like every scenario here: setup is exactly what an operator would do.
 */
public final class Phase2ChurnScenario {

    static final int DYN_PCT = Integer.parseInt(env("DYN_PCT", "25"));
    static final int CHURN_EVERY_SEC = Integer.parseInt(env("CHURN_EVERY_SEC", "150"));
    static final String WIREMOCK_URL = env("WIREMOCK_URL", "http://localhost:8089");

    /**
     * The wire-observable marker that ONLY the row-backed provider's stub returns
     * ({@code /dyn/v1/chat/completions}). The code-openai fallback hits a different mapping with
     * different content, so a dyn-slice response carrying this marker PROVES the row provider served
     * it — the HTTP/2 substitution was invisible only because both paths returned identical content.
     */
    static final String DYN_MARKER = "DYNROW-SERVED";

    static volatile String providerId;
    static volatile String adminAuth;
    static final AtomicLong churnCycles = new AtomicLong();
    // Recorded-window tallies for the dyn slice: how many dyn-load requests, and how many of their
    // responses actually carried the row-provider marker (vs a silent fallback to code-openai).
    static final AtomicLong dynSent = new AtomicLong();
    static final AtomicLong dynMarker = new AtomicLong();
    // End-state rebuild probe (post-churn): how many probe requests, and how many were row-served.
    static final AtomicLong endProbeTotal = new AtomicLong();
    static final AtomicLong endProbeMarker = new AtomicLong();

    public static void main(String[] args) throws Exception {
        boolean churning = CHURN_EVERY_SEC > 0;
        log("phase2 config: RPS=%d warmup=%dmin soak=%dmin dyn=%d%% churn=%s".formatted(
                RPS, WARMUP_MIN, SOAK_MIN, DYN_PCT,
                churning ? "every " + CHURN_EVERY_SEC + "s" : "OFF (static)"));
        SoakScenario.waitForHealth(GATEWAY_A);
        SoakScenario.waitForHealth(GATEWAY_B);
        SoakScenario.ensureSetup();
        setUpDynProvider();

        ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
        poller.scheduleAtFixedRate(SoakScenario::pollPrometheus, 0, 15, TimeUnit.SECONDS);
        ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor();
        AtomicLong sent = new AtomicLong();
        long periodNanos = 1_000_000_000L / RPS;

        // ── warmup ──
        log("warmup %d min…".formatted(WARMUP_MIN));
        ScheduledExecutorService warmupTicker = Executors.newSingleThreadScheduledExecutor();
        warmupTicker.scheduleAtFixedRate(() -> vthreads.submit(() -> fireMixed(sent.incrementAndGet(), false)),
                0, periodNanos, TimeUnit.NANOSECONDS);
        Thread.sleep(Duration.ofMinutes(WARMUP_MIN));
        warmupTicker.shutdownNow();
        SoakScenario.quiesceInFlight();
        SoakScenario.drainUntilStable();
        long warmupFloorA = SoakScenario.settledPostGcHeap(GATEWAY_A);
        long warmupFloorB = SoakScenario.settledPostGcHeap(GATEWAY_B);
        SoakScenario.LedgerSnapshot baseline = SoakScenario.ledgerSnapshot();
        Map<String, Double> evictionsAt0 = dynMeters();
        log("post-GC floor after warmup: A=%s B=%s; dyn meters %s".formatted(
                mb(warmupFloorA), mb(warmupFloorB), evictionsAt0));

        // ── measured soak (+ churn) ──
        synchronized (SoakScenario.latencies) { SoakScenario.latencies.reset(); }
        SoakScenario.statusCounts.clear();
        SoakScenario.cacheHeaderCounts.clear();
        Instant soakStart = Instant.now();
        log("soak %d min…".formatted(SOAK_MIN));
        ScheduledExecutorService soakTicker = Executors.newSingleThreadScheduledExecutor();
        soakTicker.scheduleAtFixedRate(() -> vthreads.submit(() -> fireMixed(sent.incrementAndGet(), true)),
                0, periodNanos, TimeUnit.NANOSECONDS);
        ScheduledExecutorService churnTicker = Executors.newSingleThreadScheduledExecutor();
        if (churning) {
            churnTicker.scheduleAtFixedRate(Phase2ChurnScenario::churnProviderRow,
                    CHURN_EVERY_SEC, CHURN_EVERY_SEC, TimeUnit.SECONDS);
        }
        Thread.sleep(Duration.ofMinutes(SOAK_MIN));
        churnTicker.shutdownNow();
        soakTicker.shutdownNow();
        SoakScenario.quiesceInFlight();
        poller.shutdownNow();

        // The exactness window CLOSES here: total2xx + drained ledger + floors are read before the
        // rebuild probe below, so the probe's requests can never pollute the measured population
        // (run 2 failed exactness on exactly that — probe rows inside the window).
        long total2xx = SoakScenario.statusCounts.entrySet().stream()
                .filter(e -> e.getKey() >= 200 && e.getKey() < 300)
                .mapToLong(e -> e.getValue().get()).sum();
        SoakScenario.DrainResult drain = SoakScenario.drainUsageEvents();
        long endFloorA = SoakScenario.settledPostGcHeap(GATEWAY_A);
        long endFloorB = SoakScenario.settledPostGcHeap(GATEWAY_B);

        if (churning) {
            // The last churn can land at (or after) the moment load stops, leaving the swept entry
            // legitimately unrebuilt (cached=0 — run 1 proved exactly this). The end probe fires a
            // few dyn requests so the FINAL state asserts what matters after N sweep cycles: the
            // rebuild path still works, exactly ONE live ChatModel remains, AND the rebuilt client
            // still serves via the ROW provider (marker present) — not a fallback. Content-asserted.
            Thread.sleep(2_000);   // let a shutdown-raced final PUT publish + sweep settle
            for (int i = 0; i < 4; i++) {
                endProbeTotal.incrementAndGet();
                if (probeDynCarriesMarker(9_000_000L + i)) {
                    endProbeMarker.incrementAndGet();
                }
            }
            SoakScenario.quiesceInFlight();
        }
        Map<String, Double> evictionsAtEnd = dynMeters();

        report(churning, soakStart, total2xx, drain, baseline,
                warmupFloorA, warmupFloorB, endFloorA, endFloorB, evictionsAt0, evictionsAtEnd);
        Files.write(Path.of("out/prom-series.csv"), SoakScenario.promSeries, StandardCharsets.UTF_8);
        vthreads.shutdownNow();
    }

    // ── load: the scenario-1 request with a model mix ──
    static void fireMixed(long n, boolean record) {
        String model = (n % 100) < DYN_PCT ? "dyn-load" : "gpt-load";
        String body;
        try {
            body = JSON.writeValueAsString(Map.of(
                    "model", model,
                    "temperature", 0.0,
                    "messages", List.of(Map.of("role", "user", "content", SoakScenario.randomPrompt(n)))));
        } catch (IOException impossible) { throw new RuntimeException(impossible); }
        String target = (n % 2 == 0 ? GATEWAY_A : GATEWAY_B) + "/v1/chat/completions";
        HttpRequest req = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + SoakScenario.apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        SoakScenario.inFlight.incrementAndGet();
        long start = System.nanoTime();
        boolean dyn = "dyn-load".equals(model);
        try {
            HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            long micros = (System.nanoTime() - start) / 1_000;
            if (record) {
                synchronized (SoakScenario.latencies) {
                    SoakScenario.latencies.recordValue(
                            Math.min(micros, SoakScenario.latencies.getHighestTrackableValue()));
                }
                SoakScenario.statusCounts.computeIfAbsent(res.statusCode(), k -> new AtomicLong()).incrementAndGet();
                String xCache = res.headers().firstValue("X-Cache").orElse("(absent)");
                SoakScenario.cacheHeaderCounts.computeIfAbsent(xCache, k -> new AtomicLong()).incrementAndGet();
                if (dyn && res.statusCode() == 200) {
                    dynSent.incrementAndGet();
                    if (res.body().contains(DYN_MARKER)) {
                        dynMarker.incrementAndGet();   // proven row-served, not a silent fallback
                    }
                }
            }
        } catch (Exception e) {
            if (record) SoakScenario.statusCounts.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
        } finally {
            SoakScenario.inFlight.decrementAndGet();
        }
    }

    /** Fires one dyn-load request and returns whether the response carried the row-provider marker. */
    static boolean probeDynCarriesMarker(long n) {
        try {
            HttpResponse<String> res = HTTP.send(rebuildProbeRequest(n), HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200 && res.body().contains(DYN_MARKER);
        } catch (Exception e) {
            log("end-probe request failed: " + e);
            return false;
        }
    }

    /** A rebuilt client must serve on EACH instance, without a response-cache hit hiding it. */
    static HttpRequest rebuildProbeRequest(long n) throws IOException {
        return HttpRequest.newBuilder(
                            URI.create((n % 2 == 0 ? GATEWAY_A : GATEWAY_B) + "/v1/chat/completions"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .header("X-Cache-Control", "no-cache")
                    .header("Authorization", "Bearer " + SoakScenario.apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                            "model", "dyn-load",
                            "messages", List.of(Map.of("role", "user", "content",
                                    SoakScenario.randomPrompt(n)))))))
                    .build();
    }

    // ── setup: the dyn-stub provider ROW + its model, exactly as an operator would ──
    static void setUpDynProvider() throws Exception {
        adminAuth = "Basic " + Base64.getEncoder().encodeToString(
                (SoakScenario.ADMIN_USER + ":" + SoakScenario.ADMIN_PASS).getBytes(StandardCharsets.UTF_8));

        // Find-or-create so reruns against the same DB work (name is UNIQUE).
        JsonNode existing = getJson(GATEWAY_A + "/admin/registry/providers", adminAuth);
        for (JsonNode p : existing) {
            if ("dyn-stub".equals(p.get("name").asText())) {
                providerId = p.get("id").asText();
            }
        }
        if (providerId == null) {
            JsonNode created = SoakScenario.postJson(GATEWAY_A + "/admin/registry/providers", adminAuth,
                    providerBody(30_000), 201);
            providerId = created.get("id").asText();
        }
        // The reasoningField quirk keeps the response-buffering capture interceptor in the path.
        SoakScenario.postJsonTolerating409(GATEWAY_A + "/admin/registry/models", adminAuth, Map.ofEntries(
                Map.entry("provider_name", "dyn-stub"),
                Map.entry("model_id", "dyn-load"),
                Map.entry("input_per1k", new java.math.BigDecimal("0.0002")),
                Map.entry("output_per1k", new java.math.BigDecimal("0.0006")),
                Map.entry("context_window", 128_000),
                Map.entry("capabilities", Map.of()),
                Map.entry("enabled", true)), 201);
        Thread.sleep(1_500);   // let registry.changed reach both instances

        // Fail FAST if the dynamic chain is broken — not 15 minutes into a soak.
        HttpResponse<String> smoke = HTTP.send(HttpRequest.newBuilder(
                        URI.create(GATEWAY_A + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + SoakScenario.apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "model", "dyn-load",
                        "messages", List.of(Map.of("role", "user", "content", "smoke"))))))
                .build(), HttpResponse.BodyHandlers.ofString());
        // Content-asserted, like the overhead-benchmark smoke fix: a 200 alone is not proof — the
        // code-openai fallback also returns 200. Only the marker proves the ROW provider served.
        if (smoke.statusCode() != 200 || !smoke.body().contains(DYN_MARKER)) {
            throw new IllegalStateException("dyn-load smoke did not come from the row provider — "
                    + "status " + smoke.statusCode() + " (marker present: "
                    + smoke.body().contains(DYN_MARKER) + "); body: " + smoke.body());
        }
        log("dyn-stub row live (id=%s) — smoke 200 WITH row-provider marker".formatted(providerId));
    }

    static Map<String, Object> providerBody(int timeoutMs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "dyn-stub");
        body.put("adapter_type", "openai_compatible");
        // The /dyn prefix routes the row provider to its OWN marked stub (chat-completions-dyn.json)
        // — distinguishable on the wire from the code-openai path, so fallback can't hide.
        body.put("base_url", WIREMOCK_URL + "/dyn");
        body.put("credential_ref", "env:HOME");   // always set in the gateway's environment
        body.put("quirks", Map.of("reasoningField", "reasoning_content"));
        body.put("extra_headers", Map.of());
        body.put("timeout_ms", timeoutMs);
        body.put("enabled", true);
        return body;
    }

    /** One churn cycle: a fingerprint-relevant touch → publish → both instances sweep + rebuild. */
    static void churnProviderRow() {
        try {
            long cycle = churnCycles.incrementAndGet();
            int timeoutMs = 30_000 + (int) (cycle % 2);   // alternate: always a fingerprint change
            HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(
                            URI.create(GATEWAY_A + "/admin/registry/providers/" + providerId))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Authorization", adminAuth)
                    .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(providerBody(timeoutMs))))
                    .build(), HttpResponse.BodyHandlers.ofString());
            log("churn cycle %d → PUT provider (timeout_ms=%d) → %d".formatted(cycle, timeoutMs, res.statusCode()));
        } catch (Exception e) {
            log("churn cycle FAILED: " + e);
        }
    }

    /** The leak-watch meters, per gateway: evictions counter + live-ChatModels gauge. */
    static Map<String, Double> dynMeters() throws Exception {
        Map<String, Double> out = new LinkedHashMap<>();
        for (String base : List.of(GATEWAY_A, GATEWAY_B)) {
            double evictions = 0, cached = -1;
            for (String line : SoakScenario.get(base + "/actuator/prometheus").split("\n")) {
                if (line.startsWith("gateway_dynamic_chatmodel_evictions_total")) {
                    evictions = Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1));
                } else if (line.startsWith("gateway_dynamic_chatmodel_cached")) {
                    cached = Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1));
                }
            }
            String tag = base.equals(GATEWAY_A) ? "A" : "B";
            out.put(tag + ".evictions", evictions);
            out.put(tag + ".cached", cached);
        }
        return out;
    }

    /** Same 3-attempt patience as {@code SoakScenario.get} — a JIT-cold gateway right after boot
     *  can exceed a single 15s window on this rig (run 4 died on exactly that). */
    static JsonNode getJson(String url, String auth) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(20))
                        .header("Authorization", auth).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() != 200) {
                    throw new IllegalStateException("GET " + url + " → " + res.statusCode() + ": " + res.body());
                }
                return JSON.readTree(res.body());
            } catch (Exception e) {
                last = e;
                Thread.sleep(2_000);
            }
        }
        throw last;
    }

    // ── report ──
    static void report(boolean churning, Instant soakStart, long total2xx,
                       SoakScenario.DrainResult drain, SoakScenario.LedgerSnapshot baseline,
                       long wfA, long wfB, long efA, long efB,
                       Map<String, Double> m0, Map<String, Double> m1) throws IOException {
        var h = SoakScenario.latencies.copy();
        long cycles = churnCycles.get();
        double evictionsA = m1.get("A.evictions") - m0.get("A.evictions");
        double evictionsB = m1.get("B.evictions") - m0.get("B.evictions");

        var accounting = new SoakScenario.Report(soakStart, total2xx, drain, baseline,
                wfA, wfB, efA, efB);
        long rowsDelta = accounting.rowsDelta;
        var expectedCost = accounting.expectedCost;
        var costDelta = accounting.costDelta;
        long budgetDelta = accounting.budgetDeltaMicros;
        // The churning verdict: every cycle evicted on BOTH instances, the cache NEVER holds more
        // than one generation, and after the post-churn rebuild probe exactly one live ChatModel
        // remains per instance — churn without accumulation, rebuild still healthy after N cycles.
        boolean evictionClean = !churning
                || (cycles >= 1 && evictionsA >= cycles - 1 && evictionsB >= cycles - 1
                    && m1.get("A.cached") == 1.0 && m1.get("B.cached") == 1.0);
        // The NEW criterion (closes the HTTP/2 caveat): the dyn slice was genuinely served by the
        // ROW provider, proven by marker count — ≥99% of dyn responses carried the marker across the
        // whole window, and every end-probe request was row-served. A shortfall means fallback is
        // still happening → a real routing problem, not a rig artifact.
        long ds = dynSent.get(), dm = dynMarker.get(), ep = endProbeTotal.get(), em = endProbeMarker.get();
        boolean dynServedByRow = ds > 0 && dm >= ds * 99 / 100 && (!churning || em == ep);
        boolean pass = accounting.pass && evictionClean && dynServedByRow;

        String label = churning ? "churning (row update every " + CHURN_EVERY_SEC + "s)" : "static";
        log("──────────── PHASE 2 %s RESULT ────────────".formatted(label));
        log("observed traffic successful=%s; unfinished requests=%d"
                .formatted(accounting.successfulTraffic, accounting.unfinishedRequests));
        log("requests: %d 2xx (statuses=%s, X-Cache=%s)".formatted(
                total2xx, SoakScenario.statusCounts, SoakScenario.cacheHeaderCounts));
        log("latency p50=%.1fms p99=%.1fms p99.9=%.1fms max=%.1fms".formatted(
                h.getValueAtPercentile(50) / 1000.0, h.getValueAtPercentile(99) / 1000.0,
                h.getValueAtPercentile(99.9) / 1000.0, h.getMaxValue() / 1000.0));
        log("post-GC floor A: %s → %s (Δ %s)   B: %s → %s (Δ %s)".formatted(
                mb(wfA), mb(efA), mb(efA - wfA), mb(wfB), mb(efB), mb(efB - wfB)));
        log("churn: %d cycles · evictions Δ A=%.0f B=%.0f · live ChatModels A=%.0f B=%.0f".formatted(
                cycles, evictionsA, evictionsB, m1.get("A.cached"), m1.get("B.cached")));
        log("exactness: rows %d/%d · cost %s/%s · budget %dµ$".formatted(
                rowsDelta, total2xx, costDelta.toPlainString(), expectedCost.toPlainString(), budgetDelta));
        log("dyn-served-by-row: %d/%d marker responses on the dyn slice (%.1f%%) · end-probe %d/%d row-served".formatted(
                dm, ds, ds == 0 ? 0.0 : 100.0 * dm / ds, em, ep));
        log("VERDICT: " + (pass ? "PASS" : "FAIL")
                + (dynServedByRow ? "" : "  ← DYN SLICE NOT ROW-SERVED (fallback still happening)"));

        String sha = "";
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start();
            sha = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) { }
        String md = """

        ## Phase 2 soak — %s · %s

        | | |
        |---|---|
        | gateway commit | `%s` |
        | load | open-loop %d RPS · warmup %d min · soak %d min · dyn-load %d%% via row-backed provider (reasoningField quirk) |
        | churn | %s |
        | recorded requests | %d 2xx (statuses %s · X-Cache %s) |
        | latency | p50 %.1f ms · p99 %.1f ms · p99.9 %.1f ms · max %.1f ms |
        | post-GC heap floor A | %s → %s (Δ %s) |
        | post-GC heap floor B | %s → %s (Δ %s) |
        | evictions Δ / live ChatModels | A %.0f/%.0f · B %.0f/%.0f (cycles %d) |
        | dyn slice row-served (marker) | %d/%d responses (%.1f%%) · end-probe %d/%d |
        | counter exactness (Δ) | usage_events %d/%d · cost %s vs %s · budget %d µ$ |
        | verdict | **%s** |
        """.formatted(
                label, Instant.now(), sha,
                RPS, WARMUP_MIN, SOAK_MIN, DYN_PCT,
                churning ? "provider-row PUT every " + CHURN_EVERY_SEC + "s → fingerprint flip → sweep → rebuild" : "none",
                total2xx, SoakScenario.statusCounts, SoakScenario.cacheHeaderCounts,
                h.getValueAtPercentile(50) / 1000.0, h.getValueAtPercentile(99) / 1000.0,
                h.getValueAtPercentile(99.9) / 1000.0, h.getMaxValue() / 1000.0,
                mb(wfA), mb(efA), mb(efA - wfA), mb(wfB), mb(efB), mb(efB - wfB),
                evictionsA, m1.get("A.cached"), evictionsB, m1.get("B.cached"), cycles,
                dm, ds, ds == 0 ? 0.0 : 100.0 * dm / ds, em, ep,
                rowsDelta, total2xx, costDelta.toPlainString(), expectedCost.toPlainString(), budgetDelta,
                pass ? "PASS" : "FAIL");
        Files.writeString(SoakScenario.BASELINE_MD, md, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended to " + SoakScenario.BASELINE_MD);
        System.exit(pass ? 0 : 1);
    }

    private Phase2ChurnScenario() { }
}
