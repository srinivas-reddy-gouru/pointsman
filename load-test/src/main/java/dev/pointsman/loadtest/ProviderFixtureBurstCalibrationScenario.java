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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Calibrates a controlled provider fixture before a gateway burst test uses it.
 *
 * <p>The offered concurrency is the gateway's admitted concurrency, rather than the much larger
 * client-side offer count. A fixture that cannot complete this traffic cleanly would make a later
 * gateway resource run ambiguous: its failures can change the gateway's circuit-breaker state.
 * This tool deliberately talks to the fixture directly and has no gateway credentials or state.
 */
public final class ProviderFixtureBurstCalibrationScenario {

    static final String FIXTURE_URL = SoakScenario.env("FIXTURE_URL",
            SoakScenario.env("WIREMOCK_URL", "http://localhost:8089") + "/v1/chat/completions");
    static final int CONCURRENCY = positive("FIXTURE_CONCURRENCY", "32");
    static final int ROUNDS = positive("FIXTURE_ROUNDS", "40");
    static final long ROUND_GAP_MS = nonNegative("FIXTURE_ROUND_GAP_MS", "300");
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public static void main(String[] args) throws Exception {
        long offered = (long) CONCURRENCY * ROUNDS;
        AtomicLong completed = new AtomicLong();
        AtomicLong ok = new AtomicLong();
        AtomicLong failed = new AtomicLong();
        Histogram latency = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);

        Instant started = Instant.now();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < ROUNDS; round++) {
                CountDownLatch ready = new CountDownLatch(CONCURRENCY);
                CountDownLatch begin = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(CONCURRENCY);
                for (int request = 0; request < CONCURRENCY; request++) {
                    int id = round * CONCURRENCY + request;
                    workers.submit(() -> {
                        ready.countDown();
                        try {
                            begin.await();
                            long elapsed = request(id);
                            completed.incrementAndGet();
                            if (elapsed >= 0) {
                                ok.incrementAndGet();
                                synchronized (latency) {
                                    latency.recordValue(Math.min(elapsed, latency.getHighestTrackableValue()));
                                }
                            } else {
                                failed.incrementAndGet();
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            failed.incrementAndGet();
                        } finally {
                            done.countDown();
                        }
                    });
                }
                if (!ready.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Fixture workers did not become ready");
                }
                begin.countDown();
                if (!done.await(35, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Fixture burst did not drain");
                }
                Thread.sleep(ROUND_GAP_MS);
            }
        }

        boolean pass = allSuccessful(offered, completed.get(), ok.get(), failed.get());
        System.out.printf("[fixture %s] url=%s offered=%d completed=%d http_200=%d failed=%d p50=%.1fms p99=%.1fms verdict=%s%n",
                Instant.now(), FIXTURE_URL, offered, completed.get(), ok.get(), failed.get(),
                latency.getTotalCount() == 0 ? 0.0 : latency.getValueAtPercentile(50) / 1000.0,
                latency.getTotalCount() == 0 ? 0.0 : latency.getValueAtPercentile(99) / 1000.0,
                pass ? "PASS" : "FAIL");
        System.out.printf("[fixture %s] elapsed=%ds%n", Instant.now(),
                Duration.between(started, Instant.now()).toSeconds());
        System.exit(pass ? 0 : 1);
    }

    static boolean allSuccessful(long offered, long completed, long ok, long failed) {
        return offered > 0 && completed == offered && ok == offered && failed == 0;
    }

    private static long request(int id) {
        String body;
        try {
            body = JSON.writeValueAsString(Map.of("model", "gpt-load",
                    "messages", List.of(Map.of("role", "user", "content", "fixture calibration " + id))));
            HttpRequest request = HttpRequest.newBuilder(URI.create(FIXTURE_URL))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            long started = System.nanoTime();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? (System.nanoTime() - started) / 1_000 : -1;
        } catch (Exception failed) {
            return -1;
        }
    }

    private static int positive(String name, String fallback) {
        int value = Integer.parseInt(SoakScenario.env(name, fallback));
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    private static long nonNegative(String name, String fallback) {
        long value = Long.parseLong(SoakScenario.env(name, fallback));
        if (value < 0) throw new IllegalArgumentException(name + " must not be negative");
        return value;
    }

    private ProviderFixtureBurstCalibrationScenario() { }
}
