package dev.pointsman.loadtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.HdrHistogram.Histogram;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * THE PROVIDER FIXTURE, MEASURED DIRECTLY at a sustained rate, before a gateway run relies on it (review of 08a20a75).
 *
 * <p>The instrumented smoke of 15 September shed most of its warmup at the gateway's intake ceiling, and the gateway
 * logged ~1,750 ms latency against a stub whose median delay is 250 ms. That points at the fixture, but gateway overload
 * responses only prove requests accumulated at admission; they do not say where the time went. This scenario removes the
 * gateway: an open-loop fixed-rate generator (ticks fire on schedule regardless of backlog) sends the soak's request
 * shape straight to the fixture and records what the fixture does with it.
 *
 * <p>It PASSES only when the fixture sustains the rate: at least 98% of the planned ticks scheduled, every scheduled
 * request started and completed, at least 99.9% answered 200, the median within a band around the stub's 250 ms, and
 * the 99th percentile under a limit. Exit 0 = PASS, 1 = a gate failed, 2 = aborted, 3 = deadline. Every executor is
 * daemon and closed in {@code finally}; the original exception is kept.
 */
public final class ProviderFixtureRateScenario {

    static final String FIXTURE_URL = SoakScenario.env("FIXTURE_URL", "http://localhost:8089/v1/chat/completions");
    static final int RPS = Integer.parseInt(SoakScenario.env("FIXTURE_RPS", "200"));
    static final int SECONDS = Integer.parseInt(SoakScenario.env("FIXTURE_SECONDS", "180"));
    static final double MIN_SUCCESS = Double.parseDouble(SoakScenario.env("FIXTURE_MIN_SUCCESS", "0.999"));
    static final double MIN_LOAD_RATIO = Double.parseDouble(SoakScenario.env("FIXTURE_MIN_LOAD_RATIO", "0.98"));
    static final long P50_MIN_MS = Long.parseLong(SoakScenario.env("FIXTURE_P50_MIN_MS", "150"));
    static final long P50_MAX_MS = Long.parseLong(SoakScenario.env("FIXTURE_P50_MAX_MS", "400"));
    static final long P99_LIMIT_MS = Long.parseLong(SoakScenario.env("FIXTURE_P99_LIMIT_MS", "1000"));
    /** Percent of requests sent with stream=true, to the SSE stub. A stream only counts as answered when its body
     *  reaches the [DONE] terminator: a 200 whose dribble was cut short is not capacity. */
    static final int STREAM_PCT = Integer.parseInt(SoakScenario.env("FIXTURE_STREAM_PCT", "0"));

    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    static final AtomicLong scheduled = new AtomicLong();
    static final AtomicLong started = new AtomicLong();
    static final AtomicLong completed = new AtomicLong();
    static final AtomicLong ok = new AtomicLong();
    static final AtomicLong streamsSent = new AtomicLong();
    static final AtomicLong streamsComplete = new AtomicLong();
    static final Map<Integer, AtomicLong> statuses = new ConcurrentHashMap<>();
    static final Map<String, AtomicLong> failures = new ConcurrentHashMap<>();
    static final Histogram latencyMicros = new Histogram(TimeUnit.MINUTES.toMicros(2), 3);

    public static void main(String[] args) {
        List<ExecutorService> executors = new java.util.concurrent.CopyOnWriteArrayList<>();
        Thread deadline = new Thread(() -> {
            try {
                Thread.sleep((SECONDS + 180L) * 1000);
                log("DEADLINE EXCEEDED: halting (exit 3)");
                System.out.flush();
                Runtime.getRuntime().halt(3);
            } catch (InterruptedException ignored) {
                // finished first
            }
        }, "fixture-deadline");
        deadline.setDaemon(true);
        deadline.start();
        int code;
        try {
            code = run(executors) ? 0 : 1;
        } catch (Throwable t) {
            log("FIXTURE ABORTED: " + t);
            t.printStackTrace(System.out);
            code = 2;
        } finally {
            for (ExecutorService executor : executors) {
                executor.shutdownNow();
            }
        }
        log("exit code " + code);
        System.out.flush();
        System.exit(code);
    }

    static boolean run(List<ExecutorService> executors) throws Exception {
        log("fixture rate test: url=%s rps=%d seconds=%d stream_pct=%d".formatted(FIXTURE_URL, RPS, SECONDS, STREAM_PCT));
        ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor();
        executors.add(vthreads);
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(SoakScenario.daemon("fixture-ticker"));
        executors.add(ticker);
        AtomicLong n = new AtomicLong();
        ticker.scheduleAtFixedRate(() -> {
            scheduled.incrementAndGet();
            long id = n.incrementAndGet();
            vthreads.submit(() -> fire(id));
        }, 0, 1_000_000_000L / RPS, TimeUnit.NANOSECONDS);
        Thread.sleep(Duration.ofSeconds(SECONDS));
        ticker.shutdownNow();
        long waitUntil = System.currentTimeMillis() + 60_000;
        while (completed.get() < started.get() && System.currentTimeMillis() < waitUntil) {
            Thread.sleep(200);
        }
        Histogram h;
        synchronized (latencyMicros) {
            h = latencyMicros.copy();
        }
        long p50 = h.getTotalCount() == 0 ? -1 : h.getValueAtPercentile(50) / 1000;
        long p90 = h.getTotalCount() == 0 ? -1 : h.getValueAtPercentile(90) / 1000;
        long p99 = h.getTotalCount() == 0 ? -1 : h.getValueAtPercentile(99) / 1000;
        long max = h.getTotalCount() == 0 ? -1 : h.getMaxValue() / 1000;
        long expected = (long) RPS * SECONDS;
        String problem = fixtureFailure(expected, scheduled.get(), started.get(), completed.get(), ok.get(), p50, p99);
        log("FIXTURE RESULT rps=%d seconds=%d expected=%d scheduled=%d started=%d completed=%d ok=%d statuses=%s latency_ms p50=%d p90=%d p99=%d max=%d streams sent=%d complete=%d"
                .formatted(RPS, SECONDS, expected, scheduled.get(), started.get(), completed.get(), ok.get(), statuses,
                        p50, p90, p99, max, streamsSent.get(), streamsComplete.get()));
        if (!failures.isEmpty()) {
            log("fixture failures: " + failures);
        }
        log("VERDICT: " + (problem == null ? "PASS" : "FAIL (" + problem + ")"));
        return problem == null;
    }

    /** The fixture's gates over one rate. Null = the fixture sustained the rate. */
    static String fixtureFailure(long expected, long scheduledTicks, long startedRequests, long completedRequests,
                                 long okRequests, long p50Ms, long p99Ms) {
        if (scheduledTicks < Math.floor(expected * MIN_LOAD_RATIO)) {
            return "insufficient load: %d scheduled of %d expected".formatted(scheduledTicks, expected);
        }
        if (startedRequests != scheduledTicks) {
            return "scheduled %d but started %d".formatted(scheduledTicks, startedRequests);
        }
        if (completedRequests != startedRequests) {
            return "started %d but completed %d".formatted(startedRequests, completedRequests);
        }
        if (okRequests < Math.ceil(completedRequests * MIN_SUCCESS)) {
            return "only %d of %d answered 200".formatted(okRequests, completedRequests);
        }
        if (p50Ms < P50_MIN_MS || p50Ms > P50_MAX_MS) {
            return "median %d ms outside %d-%d ms (the stub's median is 250 ms)".formatted(p50Ms, P50_MIN_MS, P50_MAX_MS);
        }
        if (p99Ms > P99_LIMIT_MS) {
            return "p99 %d ms above %d ms".formatted(p99Ms, P99_LIMIT_MS);
        }
        return null;
    }

    /** Same interleaving as the mixed soak: slot (id * 37) mod 100, so streams are spread, not bunched. */
    static boolean streaming(long id, int streamPct) {
        return streamPct > 0 && Math.floorMod(id * 37, 100L) < streamPct;
    }

    static void fire(long id) {
        started.incrementAndGet();
        long start = System.nanoTime();
        boolean stream = streaming(id, STREAM_PCT);
        if (stream) streamsSent.incrementAndGet();
        try {
            Map<String, Object> request = new java.util.LinkedHashMap<>();
            request.put("model", "gpt-load");
            request.put("temperature", 0.0);
            request.put("messages", List.of(Map.of("role", "user", "content", SoakScenario.randomPrompt(id))));
            if (stream) request.put("stream", true);
            String body = JSON.writeValueAsString(request);
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(FIXTURE_URL))
                            .timeout(Duration.ofSeconds(30))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer sk-load-dummy")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            statuses.computeIfAbsent(response.statusCode(), k -> new AtomicLong()).incrementAndGet();
            boolean complete = !stream || (response.body() != null && response.body().contains("data: [DONE]"));
            if (stream && complete) streamsComplete.incrementAndGet();
            if (response.statusCode() == 200 && !complete) {
                sample("stream answered 200 without the [DONE] terminator");
            } else if (response.statusCode() == 200) {
                ok.incrementAndGet();
                long micros = (System.nanoTime() - start) / 1_000;
                synchronized (latencyMicros) {
                    latencyMicros.recordValue(Math.min(micros, latencyMicros.getHighestTrackableValue()));
                }
            } else {
                sample("HTTP " + response.statusCode());
            }
        } catch (Exception e) {
            statuses.computeIfAbsent(-1, k -> new AtomicLong()).incrementAndGet();
            sample(e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            completed.incrementAndGet();
        }
    }

    static void sample(String description) {
        String key = failures.size() >= 10 && !failures.containsKey(description) ? "(other)" : description;
        failures.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
    }

    static void log(String message) {
        System.out.println("[fixture " + java.time.Instant.now() + "] " + message);
    }

    private ProviderFixtureRateScenario() {
    }
}
