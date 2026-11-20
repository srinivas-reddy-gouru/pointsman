package dev.pointsman.gateway.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.logging.SdkLoggerProviderBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OTLP log export — the third signal's LOAD-BEARING property: an exported log record carries
 * the message body, the SPAN CONTEXT (traceId/spanId, captured automatically from the shared
 * OTel context), and the MDC attributes {@code requestId}/{@code tenantId}. That triple is what
 * makes logs JOINABLE to traces in the operator's backend — without it the export is remote
 * stdout.
 *
 * <p>Mutation M-MDC: drop the {@code captureMdcAttributes} wiring in {@link OtlpLogExportConfig}
 * → the attribute assertions redden.
 *
 * <p>Capture rides the house pattern ({@code OtelTestSpanConfig}): a synchronous
 * {@code SimpleLogRecordProcessor} over a shutdown-proof wrapper of a JVM-wide in-memory sink,
 * added via Boot's {@link SdkLoggerProviderBuilderCustomizer} alongside Boot's own pipeline.
 */
@SpringBootTest(properties = {
        "pointsman.observability.otel.enabled=true",
        "pointsman.test.context-fork=otlp-log-export",
})
@ActiveProfiles("test")
class OtlpLogExportTest {

    @TestConfiguration
    static class InMemoryLogSink {
        static final InMemoryLogRecordExporter EXPORTER = InMemoryLogRecordExporter.create();

        @Bean
        SdkLoggerProviderBuilderCustomizer inMemoryLogProcessor() {
            // Synchronous + shutdown-proof (see OtelTestSpanConfig's rationale): context eviction
            // must never stop the JVM-wide sink.
            return builder -> builder.addLogRecordProcessor(SimpleLogRecordProcessor.create(
                    new io.opentelemetry.sdk.logs.export.LogRecordExporter() {
                        @Override public io.opentelemetry.sdk.common.CompletableResultCode export(
                                java.util.Collection<LogRecordData> logs) {
                            return EXPORTER.export(logs);
                        }
                        @Override public io.opentelemetry.sdk.common.CompletableResultCode flush() {
                            return EXPORTER.flush();
                        }
                        @Override public io.opentelemetry.sdk.common.CompletableResultCode shutdown() {
                            return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();
                        }
                    }));
        }
    }

    @Autowired Tracer tracer;

    @BeforeEach
    void reset() {
        InMemoryLogSink.EXPORTER.reset();
        MDC.clear();
    }

    @Test
    @DisplayName("an exported record carries body + span context + the MDC join keys (requestId/tenantId)")
    void exportedRecordIsTraceCorrelatedAndCarriesMdc() {
        Span span = tracer.nextSpan().name("otlp-log-probe").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            MDC.put("requestId", "req-otlp-42");
            MDC.put("tenantId", "tenant-otlp-7");
            LoggerFactory.getLogger("dev.pointsman.gateway.otlptest").info("otlp-correlation-probe");
        } finally {
            MDC.clear();
            span.end();
        }

        List<LogRecordData> records = InMemoryLogSink.EXPORTER.getFinishedLogRecordItems().stream()
                .filter(r -> String.valueOf(r.getBodyValue().asString()).contains("otlp-correlation-probe"))
                .toList();
        assertThat(records).as("the probe line was exported").hasSize(1);
        LogRecordData record = records.get(0);

        // trace correlation: the record carries the SAME trace/span the probe was logged under
        assertThat(record.getSpanContext().isValid()).as("span context captured").isTrue();
        assertThat(record.getSpanContext().getTraceId()).isEqualTo(span.context().traceId());

        // the MDC join keys ride as attributes (M-MDC's target)
        var attrs = record.getAttributes().asMap().entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(e -> e.getKey().getKey(), e -> String.valueOf(e.getValue())));
        assertThat(attrs).containsEntry("requestId", "req-otlp-42");
        assertThat(attrs).containsEntry("tenantId", "tenant-otlp-7");
    }

    @Test
    @DisplayName("the console pattern is untouched — the export is additive, yml stays the authority")
    void consolePatternIsByteIdentical(@Autowired org.springframework.core.env.Environment env) {
        assertThat(env.getProperty("logging.pattern.console")).isEqualTo(
                "%d{yyyy-MM-dd HH:mm:ss.SSS} [%thread] %-5level [%X{requestId}] [%X{tenantId}] "
                        + "[%X{traceId}/%X{spanId}] %logger{36} - %msg%n");
    }
}
