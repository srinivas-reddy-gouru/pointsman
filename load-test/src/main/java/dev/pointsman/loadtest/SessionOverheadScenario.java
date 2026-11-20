package dev.pointsman.loadtest;

import org.HdrHistogram.Histogram;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static dev.pointsman.loadtest.SoakScenario.GATEWAY_A;
import static dev.pointsman.loadtest.SoakScenario.HTTP;
import static dev.pointsman.loadtest.SoakScenario.env;
import static dev.pointsman.loadtest.SoakScenario.log;

/**
 * OVERHEAD PER SESSION, not per request: a 30-turn conversation against a stub with realistic
 * injected latency, measured end to end.
 *
 * <p><b>Why a second scenario rather than another percentile in the first one.</b>
 * {@link OverheadScenario} answers "what does one request cost", and it answers it against a
 * ZERO-delay stub so the gateway's own time is not buried. That is the right method for that
 * question and the wrong shape for this one. Real work is a loop: an agent takes many turns to
 * finish one task, so what a user waits for is the SESSION, and what matters is the gateway's
 * share of it. A per-request p99 of a millisecond and a per-session cost of thirty milliseconds
 * are the same fact, but only the second one answers "should I care".
 *
 * <p>The stub here injects the soak's lognormal delay (median 250 ms) rather than answering
 * instantly, because the ratio IS the finding: overhead that is large against a zero-delay stub is
 * small against a real provider, and stating it only the first way overstates it. Both numbers are
 * reported, and the percentage is the one to quote.
 *
 * <p><b>Turns are sequential within a session and sessions run concurrently</b>, which is what a
 * conversation actually is: turn N+1 cannot start until turn N returns. Sessions are independent,
 * so several run at once to keep the box busy the way real traffic would.
 *
 * <p><b>On the cache.</b> A fresh conversation does not hit: the default context mode folds every
 * earlier turn into the key byte-exactly, so turn three only matches when turns one and two did.
 * That is the cache being correct, not the cache failing, and this scenario reports the hit rate
 * rather than assuming one. The repeat arm ({@code REPEAT_SESSIONS=true}) replays the SAME
 * conversation, which is the shape that does hit, and the difference between the two arms is the
 * honest statement of what the cache buys a multi-turn workload.
 *
 * <p>Setup is {@link SoakScenario#ensureSetup()}, deliberately not a fourth copy. Three scenarios
 * each carrying their own setup is why one retired API field broke all three at once.
 */
public final class SessionOverheadScenario {

    static final int SESSIONS = Integer.parseInt(env("SESSIONS", "30"));
    static final int TURNS = Integer.parseInt(env("TURNS", "30"));
    static final int CONCURRENCY = Integer.parseInt(env("SESSION_CONCURRENCY", "4"));
    static final boolean REPEAT_SESSIONS = Boolean.parseBoolean(env("REPEAT_SESSIONS", "false"));
    static final String WIREMOCK_URL = env("WIREMOCK_URL", "http://localhost:8089");
    static final String MODEL = env("SESSION_MODEL", "gpt-load");

    static final String DIRECT_CHAT = WIREMOCK_URL + "/v1/chat/completions";
    static final String GATEWAY_CHAT = GATEWAY_A + "/v1/chat/completions";

    /** One leg's session wall times, plus what the gateway said about caching along the way. */
    record SessionLeg(String name, Histogram sessionMillis, AtomicLong turns, AtomicLong nonOk,
                      AtomicLong cacheHits, Map<String, Double> stageDelta) { }

    public static void main(String[] args) throws Exception {
        log("session config: %d sessions x %d turns, concurrency %d, repeat=%s, model=%s"
                .formatted(SESSIONS, TURNS, CONCURRENCY, REPEAT_SESSIONS, MODEL));
        SoakScenario.waitForHealth(GATEWAY_A);
        SoakScenario.ensureSetup();

        SessionLeg direct = runLeg("direct (stub, no gateway)", false);
        SessionLeg gateway = runLeg("gateway (full path)", true);

        boolean pass = sane(direct) & sane(gateway);
        report(direct, gateway, pass);
        System.exit(pass ? 0 : 1);
    }

    // -- one leg: SESSIONS conversations, TURNS sequential turns each ---------

    static SessionLeg runLeg(String name, boolean viaGateway) throws Exception {
        log("-- leg: %s, %d sessions of %d turns --".formatted(name, SESSIONS, TURNS));
        Histogram sessionMillis = new Histogram(TimeUnit.MINUTES.toMillis(10), 3);
        AtomicLong turns = new AtomicLong();
        AtomicLong nonOk = new AtomicLong();
        AtomicLong cacheHits = new AtomicLong();

        Map<String, Double> before = viaGateway ? RunFacts.stageCounts(GATEWAY_A) : Map.of();
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        List<java.util.concurrent.Future<?>> running = new ArrayList<>();
        for (int s = 0; s < SESSIONS; s++) {
            final long session = s;
            running.add(pool.submit(() -> {
                // A session is one conversation: the transcript GROWS every turn, which is what
                // makes turn 30 a different (and larger) request than turn 1. Sending 30 identical
                // one-turn requests would measure something no agent ever does.
                List<Map<String, String>> transcript = new ArrayList<>();
                long start = System.nanoTime();
                for (int t = 0; t < TURNS; t++) {
                    transcript.add(Map.of("role", "user", "content", turnPrompt(session, t)));
                    try {
                        HttpResponse<String> res = HTTP.send(request(viaGateway, transcript),
                                HttpResponse.BodyHandlers.ofString());
                        turns.incrementAndGet();
                        if (res.statusCode() != 200) {
                            nonOk.incrementAndGet();
                        }
                        if (res.headers().firstValue("X-Cache").orElse("").toUpperCase().contains("HIT")) {
                            cacheHits.incrementAndGet();
                        }
                        // The assistant's reply joins the transcript, so the next turn carries it.
                        transcript.add(Map.of("role", "assistant", "content", "ack " + t));
                    } catch (Exception e) {
                        nonOk.incrementAndGet();
                    }
                }
                long millis = (System.nanoTime() - start) / 1_000_000;
                synchronized (sessionMillis) {
                    sessionMillis.recordValue(Math.min(millis, sessionMillis.getHighestTrackableValue()));
                }
            }));
        }
        for (var f : running) {
            f.get();
        }
        pool.shutdownNow();

        Histogram copy;
        synchronized (sessionMillis) { copy = sessionMillis.copy(); }
        Map<String, Double> delta = viaGateway
                ? RunFacts.stageDelta(before, RunFacts.stageCounts(GATEWAY_A)) : Map.of();
        log("%s: %d sessions, %d turns, p50=%dms p99=%dms, non-200=%d, cache hits=%d"
                .formatted(name, copy.getTotalCount(), turns.get(),
                        copy.getValueAtPercentile(50), copy.getValueAtPercentile(99),
                        nonOk.get(), cacheHits.get()));
        return new SessionLeg(name, copy, turns, nonOk, cacheHits, delta);
    }

    static HttpRequest request(boolean viaGateway, List<Map<String, String>> transcript) {
        String url = viaGateway ? GATEWAY_CHAT : DIRECT_CHAT;
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
        if (viaGateway && OverheadScenario.SEND_AUTH) {
            b = b.header("Authorization", "Bearer " + SoakScenario.apiKey);
        }
        try {
            return b.POST(HttpRequest.BodyPublishers.ofString(SoakScenario.JSON.writeValueAsString(
                    Map.of("model", MODEL, "temperature", 0.0,
                            "messages", List.copyOf(transcript))))).build();
        } catch (Exception impossible) {
            throw new RuntimeException(impossible);
        }
    }

    /**
     * The turn's text. With {@code REPEAT_SESSIONS} every session speaks the SAME words, so the
     * second session onward is the cache's best case; otherwise each session is its own
     * conversation and misses by construction, which is the default because it is the common case.
     */
    static String turnPrompt(long session, int turn) {
        long seed = REPEAT_SESSIONS ? 7_100_000L + turn : 7_200_000L + session * 1000 + turn;
        return SoakScenario.randomPrompt(seed);
    }

    // -- gates and report ----------------------------------------------------

    static boolean sane(SessionLeg leg) {
        return sane(leg, (long) SESSIONS * TURNS);
    }

    static boolean sane(SessionLeg leg, long expected) {
        boolean pass = expected > 0 && leg.turns().get() * 100 >= expected * 99
                && leg.nonOk().get() * 100 <= expected;
        if (!pass) {
            log("SANITY FAIL on %s: %d/%d turns, %d non-200"
                    .formatted(leg.name(), leg.turns().get(), expected, leg.nonOk().get()));
        }
        return pass;
    }

    static void report(SessionLeg direct, SessionLeg gateway, boolean pass) throws Exception {
        long dP50 = direct.sessionMillis().getValueAtPercentile(50);
        long gP50 = gateway.sessionMillis().getValueAtPercentile(50);
        long dP99 = direct.sessionMillis().getValueAtPercentile(99);
        long gP99 = gateway.sessionMillis().getValueAtPercentile(99);
        double pctP50 = dP50 == 0 ? 0 : (gP50 - dP50) * 100.0 / dP50;
        double perTurnP50 = TURNS == 0 ? 0 : (gP50 - dP50) / (double) TURNS;

        log("------------ SESSION OVERHEAD RESULT ------------");
        log("added wall time per %d-turn session: p50 %+d ms (%.1f%%), p99 %+d ms"
                .formatted(TURNS, gP50 - dP50, pctP50, gP99 - dP99));
        log("which is %+.2f ms per turn at p50".formatted(perTurnP50));
        log("VERDICT: " + (pass ? "PASS" : "FAIL"));

        String flags = OverheadScenario.configurationLine()
                + ", gates=completed_turns>=99% non_200<=1%";
        String md = """

        ## Session run %s (arm: %s)

        A %d-turn conversation, %d sessions, %d at a time, against the lognormal-delay stub
        (median 250 ms) rather than the zero-delay one. Reported per SESSION, because that is
        what an agentic workload waits for.

        | | |
        |---|---|
        | arm | `%s` |
        | gateway commit | `%s` |
        | host | %s, %s, %d cores |
        | flags | %s |
        | repeat sessions | %s |

        | leg | sessions | turns | p50 | p99 | non-200 | X-Cache hits |
        |---|---|---|---|---|---|---|
        | direct (no gateway) | %d | %d | %d ms | %d ms | %d | n/a |
        | gateway (full path) | %d | %d | %d ms | %d ms | %d | %d |

        **Added wall time per session:** p50 %+d ms (%.1f%% of the direct session), p99 %+d ms.
        That is %+.2f ms per turn at p50, against a provider answering in ~250 ms per turn.

        Per-stage counts for the gateway leg (delta over this leg only): %s.

        Sanity: %s.
        """.formatted(
                Instant.now(), RunFacts.ARM,
                TURNS, SESSIONS, CONCURRENCY,
                RunFacts.ARM, RunFacts.gitSha(),
                RunFacts.hostKind(), RunFacts.cpuModel(), Runtime.getRuntime().availableProcessors(),
                flags, REPEAT_SESSIONS,
                direct.sessionMillis().getTotalCount(), direct.turns().get(), dP50, dP99,
                direct.nonOk().get(),
                gateway.sessionMillis().getTotalCount(), gateway.turns().get(), gP50, gP99,
                gateway.nonOk().get(), gateway.cacheHits().get(),
                gP50 - dP50, pctP50, gP99 - dP99, perTurnP50,
                gateway.stageDelta().isEmpty() ? "none scraped" : gateway.stageDelta().toString(),
                pass ? "PASS" : "FAIL");
        Path benchmarks = Path.of(env("BENCHMARKS_MD", "../docs/benchmarks.md"));
        Files.writeString(benchmarks, md, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended to " + benchmarks);

        Path dir = Path.of(env("RESULTS_DIR", "results"));
        Files.createDirectories(dir);
        Path csv = dir.resolve("session-overhead.csv");
        boolean fresh = !Files.exists(csv);
        if (fresh) {
            Files.writeString(csv, "timestamp,arm,commit,host,flags,repeat_sessions,pass,"
                    + "sessions,turns,concurrency,"
                    + "direct_p50_ms,direct_p99_ms,gateway_p50_ms,gateway_p99_ms,"
                    + "added_p50_ms,added_p99_ms,added_pct_p50,added_per_turn_p50_ms,"
                    + "gateway_cache_hits,gateway_non_200,stages\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        Files.writeString(csv, String.join(",",
                Instant.now().toString(), csvQuote(RunFacts.ARM), csvQuote(RunFacts.gitSha()),
                csvQuote(RunFacts.hostKind()), csvQuote(flags), String.valueOf(REPEAT_SESSIONS),
                pass ? "PASS" : "FAIL",
                String.valueOf(SESSIONS), String.valueOf(TURNS), String.valueOf(CONCURRENCY),
                String.valueOf(dP50), String.valueOf(dP99),
                String.valueOf(gP50), String.valueOf(gP99),
                String.valueOf(gP50 - dP50), String.valueOf(gP99 - dP99),
                "%.2f".formatted(pctP50), "%.3f".formatted(perTurnP50),
                String.valueOf(gateway.cacheHits().get()), String.valueOf(gateway.nonOk().get()),
                csvQuote(gateway.stageDelta().toString())) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        log("appended a row to " + csv.toAbsolutePath());
    }

    private static String csvQuote(String value) {
        return '"' + (value == null ? "" : value.replace("\"", "\"\"")) + '"';
    }

    private SessionOverheadScenario() { }
}
