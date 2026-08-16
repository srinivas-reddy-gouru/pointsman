package dev.pointsman.gateway.observability;

import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.awaitility.Awaitility;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;

/**
 * The {@code @WithOtelTracing} capture backend: a static {@link InMemorySpanExporter} fed by a
 * {@code SimpleSpanProcessor} bean that Boot's tracing autoconfig picks up alongside its own
 * pipeline (SpanProcessor beans are additive). Synchronous processing is deliberate and TEST-ONLY:
 * a finished span is visible to assertions immediately, no batch-flush races.
 *
 * <p>The exporter is deliberately NOT itself a {@code SpanExporter} bean — Boot would also wire it
 * into its autoconfigured BatchSpanProcessor and every span would arrive twice.
 */
@TestConfiguration
public class OtelTestSpanConfig {

    /** Shared across contexts (the SDK pipeline is per-context; the sink is JVM-wide). */
    public static final InMemorySpanExporter EXPORTER = InMemorySpanExporter.create();

    @Bean
    SpanProcessor inMemorySpanProcessor() {
        // Wrap the shared sink so a per-context processor's shutdown (fired when Spring EVICTS this
        // context from its cache under a large estate) CANNOT stop the JVM-wide EXPORTER. Without this,
        // one evicted @WithOtelTracing context calls SimpleSpanProcessor.shutdown() → EXPORTER.shutdown()
        // → isStopped=true → every later test captures [] (a latent harness fragility, order-dependent).
        return SimpleSpanProcessor.create(new io.opentelemetry.sdk.trace.export.SpanExporter() {
            @Override public io.opentelemetry.sdk.common.CompletableResultCode export(
                    java.util.Collection<io.opentelemetry.sdk.trace.data.SpanData> spans) {
                return EXPORTER.export(spans);
            }
            @Override public io.opentelemetry.sdk.common.CompletableResultCode flush() {
                return EXPORTER.flush();
            }
            @Override public io.opentelemetry.sdk.common.CompletableResultCode shutdown() {
                return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();   // never stop the shared sink
            }
        });
    }

    /** Call in {@code @BeforeEach}: assertions must only see the current test's spans. */
    public static void reset() {
        EXPORTER.reset();
    }

    /** All finished spans so far (immediate — the processor is synchronous). */
    public static List<SpanData> finishedSpans() {
        return EXPORTER.getFinishedSpanItems();
    }

    /**
     * Waits for a span matching {@code predicate} to finish (streaming/async paths end spans on
     * other threads) and returns the full snapshot at that moment.
     */
    public static List<SpanData> awaitSpan(Predicate<SpanData> predicate, Duration timeout) {
        Awaitility.await().atMost(timeout).untilAsserted(() ->
                org.assertj.core.api.Assertions.assertThat(
                        EXPORTER.getFinishedSpanItems().stream().anyMatch(predicate))
                        .as("a span matching the predicate finished")
                        .isTrue());
        return EXPORTER.getFinishedSpanItems();
    }
}
