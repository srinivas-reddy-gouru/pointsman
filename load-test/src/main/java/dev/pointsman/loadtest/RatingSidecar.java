package dev.pointsman.loadtest;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sparse, late, revised and withdrawn ratings for the balanced group cohort (adaptive endurance packet, accountable-bandit
 * campaign, 17 Oct 2026). A deterministic draw on the request number - never on time or a shared random source - picks
 * {@code SOAK_RATING_BP} basis points of the measured {@code grp_bal} answers (default 200 = 2%); each is rated through
 * {@code POST /v1/feedback} with the answer's own {@code X-Decision-Receipt}, after a seeded delay of 1..300 s (inside the
 * decision memory). Of those, 10% are later revised once (revision 1, the opposite rating) and 5% withdrawn (revision 2,
 * {@code retract: true}; a withdrawal always carries a revision above the rating's). The receipt is a signed token: it is
 * sent, never written to evidence. What happened to every rating is counted by HTTP status and kind, and ratings still
 * waiting when the measured window ends are cancelled and counted as such - the run is never extended to send them.
 */
final class RatingSidecar {

    static final long RATING_BP = Long.parseLong(SoakScenario.env("SOAK_RATING_BP", "200"));
    static final long SEED = Long.parseLong(SoakScenario.env("SOAK_RATING_SEED", "20261017"));

    private static final ScheduledExecutorService TIMER = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "rating-sidecar");
        t.setDaemon(true);
        return t;
    });
    private static final Map<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();
    private static volatile boolean open = true;

    private RatingSidecar() { }

    /** splitmix64: a well-mixed, seeded, pure function of the request number. */
    static long mix(long n) {
        long z = n + SEED * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Whether answer {@code n} is rated (basis points of 10,000). */
    static boolean rated(long n) {
        return Math.floorMod(mix(n), 10_000L) < RATING_BP;
    }

    /** The first rating: +1 or -1, decided by the same draw. */
    static int rating(long n) {
        return (mix(n) >>> 20 & 1L) == 0 ? 1 : -1;
    }

    /** 0 = rated once, 1 = then revised, 2 = then withdrawn (10% / 5% of the rated). */
    static int followUp(long n) {
        long b = Math.floorMod(mix(n) >>> 32, 100L);
        return b < 10 ? 1 : b < 15 ? 2 : 0;
    }

    /** Seconds after the answer the first rating is sent: 1..300. */
    static long delaySeconds(long n) {
        return 1 + Math.floorMod(mix(n) >>> 12, 300L);
    }

    static void count(String what) {
        COUNTS.computeIfAbsent(what, k -> new AtomicLong()).incrementAndGet();
    }

    /** Called for every measured 200 {@code grp_bal} answer; a missing receipt is counted, never invented. */
    static void maybeSchedule(long n, String receipt) {
        if (!rated(n) || !open) return;
        if (receipt == null || receipt.isBlank()) {
            count("receipt_missing");
            return;
        }
        count("scheduled");
        long delay = delaySeconds(n);
        int first = rating(n);
        int follow = followUp(n);
        TIMER.schedule(() -> post(receipt, first, 0, false, "rating"), delay, TimeUnit.SECONDS);
        if (follow == 1) {
            TIMER.schedule(() -> post(receipt, -first, 1, false, "revision"), delay + 30, TimeUnit.SECONDS);
        } else if (follow == 2) {
            TIMER.schedule(() -> post(receipt, 0, 2, true, "withdrawal"), delay + 30, TimeUnit.SECONDS);
        }
    }

    static void post(String receipt, int rating, int revision, boolean retract, String kind) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision_id", receipt);
        body.put("revision", revision);
        if (retract) body.put("retract", true); else body.put("rating", rating);
        try {
            HttpResponse<String> res = SoakScenario.HTTP.send(HttpRequest.newBuilder(
                            URI.create(SoakScenario.GATEWAY_A + "/v1/feedback"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + SoakScenario.apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(SoakScenario.JSON.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
            count(kind + "_" + res.statusCode());
        } catch (Exception e) {
            count(kind + "_" + e.getClass().getSimpleName());
        }
    }

    /** Stop scheduling, cancel what has not been sent (counted), wait briefly for in-flight posts, write the facts. */
    static void finish(Path evidence) throws Exception {
        open = false;
        int cancelled = TIMER.shutdownNow().size();
        for (int i = 0; i < cancelled; i++) count("not_sent_at_end");
        TIMER.awaitTermination(30, TimeUnit.SECONDS);
        StringBuilder json = new StringBuilder("{\"rating_bp\": " + RATING_BP + ", \"seed\": " + SEED + ", \"counts\": {");
        COUNTS.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e ->
                json.append(json.charAt(json.length() - 1) == '{' ? "" : ", ")
                        .append('"').append(e.getKey()).append("\": ").append(e.getValue().get()));
        json.append("}}\n");
        Files.writeString(evidence.resolve("ratings.json"), json.toString(), StandardCharsets.UTF_8);
    }
}
