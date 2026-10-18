package dev.pointsman.loadtest;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Sparse, late, revised and withdrawn ratings for the balanced group cohort (adaptive endurance packet; record contract
 * v2, closure batch, 18 Oct 2026).
 *
 * <p><b>Selection.</b> A deterministic draw on the request number - never on time or a shared random source - picks
 * {@code SOAK_RATING_BP} basis points of the measured {@code grp_bal} answers (default 50 = 0.5%). Each is rated through
 * {@code POST /v1/feedback} with the answer's own {@code X-Decision-Receipt}, after a seeded delay of 1..300 s (inside
 * the decision memory). Follow-ups go by the rated decision's ORDINAL, so a short stage exercises every path for certain:
 * of every eight rated decisions, the fourth is revised once (revision 1, the opposite rating) and the seventh is
 * withdrawn (revision 2, {@code retract: true}), 30 s after its rating.
 *
 * <p><b>Window.</b> {@link #start} names the measured window. No rating is selected in its last {@code
 * SOAK_RATING_CUTOFF_MS} (default 360 s: the longest delay, a follow-up and pacing slack), so every operation comes due
 * inside the window. {@link #finish} then waits up to {@code SOAK_RATING_DRAIN_MS} past the window's end (default 180 s)
 * for paced sends, before anything is given up.
 *
 * <p><b>Pacing.</b> Posts are PACED under the gateway's per-key feedback limit (a token bucket of 5 a minute, burst 5),
 * as a well-behaved client paces itself: a post that comes due is sent at the first slot {@code SOAK_RATING_SPACING_MS}
 * (default 15 s, above the bucket's 12 s refill) after the previous one, delayed and never dropped. So a refusal is the
 * gateway's, never the workload's (rehearsal ar4 rated 2% unpaced and 21% were refused 429).
 *
 * <p><b>Record contract v2.</b> Every operation's fate is one line of {@code rating-ops.jsonl}, written when the
 * operation ends. Fields:
 * <ul>
 *   <li>{@code op}: the operation identity, {@code decision_id|revision}, the learner's own identity for it;</li>
 *   <li>{@code decision_id}, {@code kind} ({@code rating} / {@code revision} / {@code withdrawal}), {@code revision},
 *       {@code rating} (null for a withdrawal);</li>
 *   <li>the times, in epoch milliseconds: {@code answered_at_ms}, {@code due_at_ms}, {@code slot_at_ms},
 *       {@code sent_at_ms};</li>
 *   <li>{@code status}: the HTTP status, null when nothing was sent;</li>
 *   <li>{@code error}: the transport exception class, or null;</li>
 *   <li>{@code outcome}: one of
 *     <ul>
 *       <li>{@code sent}: a response came back, whatever its status;</li>
 *       <li>{@code transport_error};</li>
 *       <li>{@code not_sent_at_drain}: still waiting at the drain deadline, with its due and slot times;</li>
 *       <li>{@code receipt_missing} or {@code decision_id_missing}: the answer carried neither, so nothing could be
 *           sent.</li>
 *     </ul></li>
 * </ul>
 * {@code ratings.json} sums the same operations by kind and status, and declares the contract the run used. The receipt
 * is a signed token: it is sent, and never written to evidence.
 */
final class RatingSidecar {

    /** How an operation is sent: the HTTP status, or an exception. Replaced in tests; the soak uses {@link #http}. */
    interface Sender {
        int send(String receipt, Map<String, Object> body) throws Exception;
    }

    /** {@code delayUnitMs} scales the 1..300 delay draw (1,000 = seconds; tests use 1). */
    record Config(long ratingBp, long seed, long spacingMs, long cutoffMs, long drainMs, long followUpDelayMs,
                  long delayUnitMs) {
        static Config fromEnv() {
            return new Config(Long.parseLong(SoakScenario.env("SOAK_RATING_BP", "50")),
                    Long.parseLong(SoakScenario.env("SOAK_RATING_SEED", "20261017")),
                    Long.parseLong(SoakScenario.env("SOAK_RATING_SPACING_MS", "15000")),
                    Long.parseLong(SoakScenario.env("SOAK_RATING_CUTOFF_MS", "360000")),
                    Long.parseLong(SoakScenario.env("SOAK_RATING_DRAIN_MS", "180000")),
                    30_000L, 1_000L);
        }
    }

    /** The one sidecar the soak uses. */
    static final RatingSidecar SOAK = new RatingSidecar(Config.fromEnv(), RatingSidecar::http, System::currentTimeMillis);

    /** Kept for the package's existing readers (MixedWorkloadTest, the driver's environment): the soak's own values. */
    static final long RATING_BP = SOAK.config.ratingBp();
    static final long SPACING_MS = SOAK.config.spacingMs();

    final Config config;
    private final Sender sender;
    private final LongSupplier clock;
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "rating-sidecar");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();
    /** Operations scheduled and not yet ended, by identity: what the drain waits for, and what it records if it gives up. */
    private final Map<String, Map<String, Object>> pending = new ConcurrentHashMap<>();
    private final AtomicLong ordinals = new AtomicLong();
    private final Pacer pacer;
    private final AtomicLong maxWaitMs = new AtomicLong();
    private volatile boolean open;
    private volatile long windowStartMs = -1;
    private volatile long windowEndMs = -1;
    private volatile long selectUntilMs = -1;
    private BufferedWriter ops;
    private Path evidence;

    RatingSidecar(Config config, Sender sender, LongSupplier clock) {
        this.config = config;
        this.sender = sender;
        this.clock = clock;
        this.pacer = new Pacer(config.spacingMs());
    }

    /** Send slots at least {@code spacingMs} apart, reserved in the order posts come due (so a decision's revision or
     *  withdrawal, due 30 s after its rating, is always sent after it). */
    static final class Pacer {
        private final long spacingMs;
        private long next = Long.MIN_VALUE;

        Pacer(long spacingMs) {
            this.spacingMs = spacingMs;
        }

        /** When a post due at {@code nowMs} may be sent: now, or one spacing after the previously reserved slot. */
        synchronized long reserve(long nowMs) {
            long slot = next == Long.MIN_VALUE ? nowMs : Math.max(nowMs, next);
            next = slot + spacingMs;
            return slot;
        }
    }

    /** splitmix64: a well-mixed, seeded, pure function of the request number. */
    long mix(long n) {
        long z = n + config.seed() * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Whether answer {@code n} is rated (basis points of 10,000). */
    boolean rated(long n) {
        return Math.floorMod(mix(n), 10_000L) < config.ratingBp();
    }

    /** The first rating: +1 or -1, decided by the same draw. */
    int rating(long n) {
        return (mix(n) >>> 20 & 1L) == 0 ? 1 : -1;
    }

    /** Seconds after the answer the first rating is sent: 1..300. */
    long delaySeconds(long n) {
        return 1 + Math.floorMod(mix(n) >>> 12, 300L);
    }

    /** 0 = rated once, 1 = then revised, 2 = then withdrawn, by the rated decision's ordinal: one in eight each. */
    static int followUpOf(long ordinal) {
        long r = Math.floorMod(ordinal, 8L);
        return r == 3 ? 1 : r == 6 ? 2 : 0;
    }

    void count(String what) {
        counts.computeIfAbsent(what, k -> new AtomicLong()).incrementAndGet();
    }

    /** Opens the measured window: ratings are selected until {@code cutoffMs} before its end. */
    synchronized void start(Path evidenceDir, long startMs, long windowMs) throws IOException {
        evidence = evidenceDir;
        windowStartMs = startMs;
        windowEndMs = startMs + windowMs;
        selectUntilMs = windowEndMs - config.cutoffMs();
        ops = Files.newBufferedWriter(evidenceDir.resolve("rating-ops.jsonl"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        open = true;
    }

    /** Called for every measured 200 {@code grp_bal} answer; a missing receipt or decision id is recorded, never invented. */
    void maybeSchedule(long n, String receipt, String decisionId) {
        if (!open || !rated(n)) return;
        long now = clock.getAsLong();
        if (now > selectUntilMs) {
            count("not_selected_after_cutoff");
            return;
        }
        long ordinal = ordinals.getAndIncrement();
        int first = rating(n);
        long due = now + delaySeconds(n) * config.delayUnitMs();
        if (decisionId == null || decisionId.isBlank()) {
            end(op(null, "rating", 0, first, now, due), "decision_id_missing", null, null);
            return;
        }
        if (receipt == null || receipt.isBlank()) {
            end(op(decisionId, "rating", 0, first, now, due), "receipt_missing", null, null);
            return;
        }
        count("scheduled");
        schedule(op(decisionId, "rating", 0, first, now, due), receipt);
        int follow = followUpOf(ordinal);
        if (follow == 1) {
            schedule(op(decisionId, "revision", 1, -first, now, due + config.followUpDelayMs()), receipt);
        } else if (follow == 2) {
            schedule(op(decisionId, "withdrawal", 2, null, now, due + config.followUpDelayMs()), receipt);
        }
    }

    private static Map<String, Object> op(String decisionId, String kind, long revision, Integer rating, long answeredAt,
                                          long due) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("op", decisionId == null ? null : decisionId + "|" + revision);
        m.put("decision_id", decisionId);
        m.put("kind", kind);
        m.put("revision", revision);
        m.put("rating", rating);
        m.put("answered_at_ms", answeredAt);
        m.put("due_at_ms", due);
        m.put("slot_at_ms", null);
        m.put("sent_at_ms", null);
        m.put("status", null);
        m.put("error", null);
        return m;
    }

    private void schedule(Map<String, Object> op, String receipt) {
        pending.put((String) op.get("op"), op);
        long delay = Math.max(0, (long) op.get("due_at_ms") - clock.getAsLong());
        try {
            timer.schedule(() -> paced(op, receipt), delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ended) {
            // finish() has run: the drain records it as not sent
        }
    }

    /** An operation that has come due: sent now if its slot is now, otherwise held to its slot (counted, with the longest
     *  wait). */
    private void paced(Map<String, Object> op, String receipt) {
        long now = clock.getAsLong();
        long slot = pacer.reserve(now);
        op.put("slot_at_ms", slot);
        long wait = slot - now;
        if (wait <= 0) {
            post(op, receipt);
            return;
        }
        count("paced");
        maxWaitMs.accumulateAndGet(wait, Math::max);
        try {
            timer.schedule(() -> post(op, receipt), wait, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ended) {
            // finish() has run: the drain records it as not sent
        }
    }

    private void post(Map<String, Object> op, String receipt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision_id", receipt);
        body.put("revision", op.get("revision"));
        if ("withdrawal".equals(op.get("kind"))) body.put("retract", true); else body.put("rating", op.get("rating"));
        op.put("sent_at_ms", clock.getAsLong());
        try {
            int status = sender.send(receipt, body);
            end(op, "sent", status, null);
        } catch (Exception e) {
            end(op, "transport_error", null, e.getClass().getSimpleName());
        }
    }

    private void end(Map<String, Object> op, String outcome, Integer status, String error) {
        String id = (String) op.get("op");
        if (id != null && pending.remove(id) == null && "not_sent_at_drain".equals(outcome)) return;
        op.put("status", status);
        op.put("error", error);
        op.put("outcome", outcome);
        count(op.get("kind") + "_" + (status != null ? String.valueOf(status) : error != null ? error : outcome));
        write(op);
    }

    private synchronized void write(Map<String, Object> op) {
        if (ops == null) return;
        try {
            ops.write(SoakScenario.JSON.writeValueAsString(op));
            ops.write('\n');
            ops.flush();
        } catch (IOException e) {
            count("record_write_failed");
        }
    }

    /** Stops selecting, waits for paced sends until the drain deadline, records what is still pending, writes the summary. */
    void finish(Path evidenceDir) throws Exception {
        open = false;
        long deadline = windowEndMs + config.drainMs();
        while (!pending.isEmpty() && clock.getAsLong() < deadline) {
            Thread.sleep(200);
        }
        timer.shutdownNow();
        timer.awaitTermination(30, TimeUnit.SECONDS);
        for (Map<String, Object> left : pending.values().toArray(Map[]::new)) {
            end(left, "not_sent_at_drain", null, null);
        }
        synchronized (this) {
            if (ops != null) ops.close();
            ops = null;
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("record_contract", "rating-ops/v2");
        summary.put("rating_bp", config.ratingBp());
        summary.put("seed", config.seed());
        summary.put("spacing_ms", config.spacingMs());
        summary.put("cutoff_ms", config.cutoffMs());
        summary.put("drain_ms", config.drainMs());
        summary.put("follow_up", "ordinal mod 8: 3 revised (revision 1), 6 withdrawn (revision 2), 30 s after the rating");
        summary.put("window_start_ms", windowStartMs);
        summary.put("window_end_ms", windowEndMs);
        summary.put("select_until_ms", selectUntilMs);
        summary.put("drain_deadline_ms", deadline);
        summary.put("rated_decisions", ordinals.get());
        summary.put("max_pacing_wait_ms", maxWaitMs.get());
        Map<String, Long> sorted = new java.util.TreeMap<>();
        counts.forEach((k, v) -> sorted.put(k, v.get()));
        summary.put("counts", sorted);
        Files.writeString((evidenceDir == null ? evidence : evidenceDir).resolve("ratings.json"),
                SoakScenario.JSON.writeValueAsString(summary) + "\n", StandardCharsets.UTF_8);
    }

    static int http(String receipt, Map<String, Object> body) throws Exception {
        HttpResponse<String> res = SoakScenario.HTTP.send(HttpRequest.newBuilder(
                        URI.create(SoakScenario.GATEWAY_A + "/v1/feedback"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + SoakScenario.apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(SoakScenario.JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        return res.statusCode();
    }
}
