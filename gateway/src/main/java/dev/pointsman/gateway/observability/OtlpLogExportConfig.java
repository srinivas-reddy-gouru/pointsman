package dev.pointsman.gateway.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OTLP LOG export — the third OTel signal (traces ride OTLP, metrics ride the Prometheus
 * scrape; application logs stopped at the console until this). The logback→OTel bridge
 * appender is attached PROGRAMMATICALLY here, deliberately not via a logback-spring.xml:
 * console logging stays wholly yml-owned ({@code logging.pattern.console}) and byte-identical
 * — this export is purely additive.
 *
 * <p><b>Attach happens at context init</b>, so the handful of pre-attach boot lines never
 * ship — that is normal for appender-based setups; do NOT "fix" it with an invasive early
 * hook. Gated by the same master switch as tracing ({@code pointsman.observability.otel.enabled});
 * the endpoint rides {@code management.otlp.logging.endpoint} (Boot's own
 * {@code OtlpLoggingAutoConfiguration} + {@code BatchLogRecordProcessor} — bounded queue,
 * DROP on overflow, never blocks a logging call: the P99 property holds structurally).
 * Collector-absent degrades to the same bounded per-batch WARN cadence tracing already has.
 *
 * <p>{@code requestId}/{@code tenantId} ride as log-record attributes ({@code
 * captureMdcAttributes}) and the span context is captured automatically from the shared OTel
 * context — that pair is what makes logs JOINABLE to traces in the operator's backend
 * (ClickHouse/SigNoz/Datadog); without it the export is just remote stdout.
 */
@Configuration
@ConditionalOnProperty(name = "pointsman.observability.otel.enabled", havingValue = "true")
public class OtlpLogExportConfig {

    /** The MDC keys exported as log-record attributes — the logs↔traces join keys. */
    static final String MDC_ATTRIBUTES = "requestId,tenantId";

    @Bean
    OtelLogBridge otelLogBridge(OpenTelemetry openTelemetry) {
        return new OtelLogBridge(openTelemetry);
    }

    /**
     * Owns the appender's lifecycle: attach on context init, DETACH on context close. The logback
     * root logger is JVM-WIDE while Spring contexts are not — without the detach, a closed context
     * (test forks; a devtools restart) leaves its appender attached forever, and a later
     * switch-off context still carries the bridge (the absence test caught exactly this).
     */
    static final class OtelLogBridge implements org.springframework.beans.factory.DisposableBean {

        private final OpenTelemetryAppender appender;

        OtelLogBridge(OpenTelemetry openTelemetry) {
            LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
            this.appender = new OpenTelemetryAppender();
            appender.setContext(context);
            appender.setCaptureMdcAttributes(MDC_ATTRIBUTES);
            appender.start();
            root(context).addAppender(appender);
            // Point the appender at THIS context's SDK (which Boot built with the SdkLoggerProvider).
            OpenTelemetryAppender.install(openTelemetry);
        }

        @Override
        public void destroy() {
            LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
            root(context).detachAppender(appender);
            appender.stop();
        }

        private static Logger root(LoggerContext context) {
            return context.getLogger(Logger.ROOT_LOGGER_NAME);
        }
    }
}
