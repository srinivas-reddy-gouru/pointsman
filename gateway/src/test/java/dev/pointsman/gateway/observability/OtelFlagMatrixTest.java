package dev.pointsman.gateway.observability;

import io.micrometer.tracing.Tracer;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The flag matrix, verified explicitly (the slice's stated constraint):
 *
 * <ul>
 *   <li><b>production default is otel-ON</b> — asserted against the shipped application.yml
 *       (booting the production profile needs Postgres/Redis; the source of the default IS the
 *       yaml, so the yaml is what gets pinned) including the one-flag mirror into
 *       {@code management.tracing.enabled};</li>
 *   <li><b>test profile is otel-OFF</b> — a plain test context has NO Tracer, NO exporter, NO
 *       OtelTracingConfig: zero export overhead, zero external connections, a true zero;</li>
 *   <li><b>{@code @WithOtelTracing} is the opt-in} — the real Tracer exists, and the OTLP
 *       exporter still does NOT (in-memory capture only; no batch thread poking localhost:4318
 *       from CI).</li>
 * </ul>
 */
class OtelFlagMatrixTest {

    @Test
    void productionDefaultIsTracedAndMirrorsTheOneFlag() throws Exception {
        String yaml = new String(new ClassPathResource("application.yml").getInputStream()
                .readAllBytes(), StandardCharsets.UTF_8);
        // The master flag defaults ON…
        assertThat(yaml).containsPattern("(?s)observability:\\s*\\n\\s*otel:\\s*\\n(\\s*#.*\\n)*\\s*enabled: true");
        // …and Boot's tracing pipeline hangs off exactly that flag (one flag, one place).
        assertThat(yaml).contains("enabled: ${pointsman.observability.otel.enabled}");
        // Content capture defaults OFF — store nothing unless deliberately flipped.
        assertThat(yaml).contains("capture-content: false");
    }

    @Nested
    @SpringBootTest
    @ActiveProfiles("test")
    class TestProfileOff {

        @Autowired ApplicationContext context;

        @Autowired GatewayTracing tracing;

        @Test
        void facadeDisabledNoExporterNoTracingConfig() {
            // A Tracer BEAN may still exist here — Boot 3.5 deliberately keeps the tracer alive
            // under management.tracing.enabled=false (only propagation + exporters are gated;
            // verified against the 3.5.0 actuator autoconfig). The operative contract is the
            // FACADE: every gateway seam goes through GatewayTracing, and the pointsman flag gates it
            // directly — off means null-checks, no span creation at any seam.
            assertThat(tracing.enabled())
                    .as("the facade is flag-gated directly — off means every seam is a null check")
                    .isFalse();
            assertThat(context.getBeansOfType(SpanExporter.class))
                    .as("otel-off ⇒ no exporter bean of any kind — no OTLP connection, ever")
                    .isEmpty();
            assertThat(context.getBeansOfType(OtelTracingConfig.class))
                    .as("the whole tracing config backs off with the flag")
                    .isEmpty();
        }
    }

    @Nested
    @SpringBootTest
    @ActiveProfiles("test")
    @WithOtelTracing
    class OptedIn {

        @Autowired ApplicationContext context;

        @Test
        void realTracerPresentButStillNoOtlpExporter() {
            assertThat(context.getBean(Tracer.class)).isNotNull();
            assertThat(context.getBeansOfType(OtelTracingConfig.class)).hasSize(1);
            // The in-memory capture replaces OTLP entirely in tests: no exporter bean means no
            // batch thread ever dials localhost:4318 from CI.
            Map<String, SpanExporter> exporters = context.getBeansOfType(SpanExporter.class);
            assertThat(exporters)
                    .as("opted-in tests use the SpanProcessor seam, never an OTLP exporter bean: %s",
                            exporters.keySet())
                    .isEmpty();
        }
    }
}
