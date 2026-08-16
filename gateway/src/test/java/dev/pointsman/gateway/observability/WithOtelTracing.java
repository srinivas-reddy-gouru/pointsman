package dev.pointsman.gateway.observability;

import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Opts a test class INTO OTel tracing (the test profile defaults it OFF so the fast suite boots
 * with zero external services). One line on the class:
 *
 * <pre>{@code @WithOtelTracing}</pre>
 *
 * flips the master flag AND replaces the export path with a deterministic in-memory one:
 * <ul>
 *   <li>{@code pointsman.observability.otel.enabled=true} — the real tracer, sampler, propagation, and
 *       every production span-creation seam are exercised exactly as deployed;</li>
 *   <li>OTLP export disabled — no batch thread poking {@code localhost:4318} from CI;</li>
 *   <li>an {@link io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter} behind a
 *       {@code SimpleSpanProcessor} (synchronous — acceptable IN TESTS ONLY, for determinism;
 *       main code exports only through Boot's async {@code BatchSpanProcessor}).</li>
 * </ul>
 *
 * Read captured spans via {@link OtelTestSpanConfig#EXPORTER}; call
 * {@link OtelTestSpanConfig#reset()} in {@code @BeforeEach} — the exporter is static because the
 * OTel SDK pipeline is per-context while tests share the JVM.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Inherited
// Boot's test framework force-disables tracing in every test context (the
// DisableObservabilityContextCustomizer) — properties alone cannot turn it on; this lifts that
// while keeping metrics at the test default.
@AutoConfigureObservability(metrics = false, tracing = true)
@TestPropertySource(properties = {
        "pointsman.observability.otel.enabled=true",
        "management.otlp.tracing.export.enabled=false"
})
@Import(OtelTestSpanConfig.class)
public @interface WithOtelTracing {
}
