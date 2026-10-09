package dev.pointsman.gateway.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.pointsman.gateway.exception.BadGatewayException;
import dev.pointsman.gateway.exception.ProviderErrorSummary;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.retry.TransientAiException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The log-boundary guard and the summary it relies on, without a Spring context: a LIBRARY-style
 * call (message argument + trailing throwable, the shape Spring AI's retry listener and
 * Resilience4j's breaker use) is re-emitted with the provider text gone and the operational
 * metadata and MDC kept; a gateway-internal throwable keeps its stack trace.
 */
class ProviderErrorLogGuardTest {

    private static final String BODY = "CANARY-HEAD-guard the user wrote a secret prompt CANARY-TAIL-guard";

    private final Logger logger = (Logger) LoggerFactory.getLogger("third.party.Library");
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        ProviderErrorLogGuard.install();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        logger.setLevel(null);
        MDC.clear();
    }

    @Test
    void aLibraryLineCarryingAProviderFailureIsReEmittedSanitizedWithItsMdc() {
        TransientAiException raw = new TransientAiException("HTTP 500 - " + BODY);
        MDC.put("requestId", "req-guard");

        logger.warn("Retry error. Retry count: {}, Exception: {}", 1, raw.getMessage(), raw);

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(event.getFormattedMessage())
                .doesNotContain("CANARY-HEAD-guard").doesNotContain("CANARY-TAIL-guard")
                .contains("Retry count: 1").contains("upstream_status=500").contains("TransientAiException");
        assertThat(event.getMDCPropertyMap()).containsEntry("requestId", "req-guard");
    }

    @Test
    void aGatewayExceptionArgumentRendersItsLogSafeTextOnly() {
        BadGatewayException mapped = new BadGatewayException("openai", "gpt-4o-mini",
                new TransientAiException("HTTP 502 - " + BODY));

        logger.debug("recorded an error: '{}'", mapped);
        logger.debug("recorded an exception as failure:", mapped);

        assertThat(appender.list).hasSize(2);
        for (ILoggingEvent e : appender.list) {
            assertThat(e.getThrowableProxy()).isNull();
            assertThat(e.getFormattedMessage()).doesNotContain("CANARY").contains("BadGatewayException")
                    .contains("provider=openai").contains("upstream_status=502");
        }
        assertThat(mapped.toString()).doesNotContain("CANARY");
        assertThat(mapped.getMessage()).as("the client-facing message is unchanged").contains("CANARY-HEAD-guard");
    }

    @Test
    void aGatewayInternalFailurePassesUntouchedWithItsStackTrace() {
        logger.error("settlement failed", new IllegalStateException("internal detail"));

        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getThrowableProxy()).isNotNull();
        assertThat(appender.list.get(0).getThrowableProxy().getMessage()).isEqualTo("internal detail");
    }

    @Test
    void theSummaryReadsTheStatusAsDigitsOnlyAndIsBoundedOnASelfReferencingChain() {
        assertThat(ProviderErrorSummary.upstreamStatus(new RuntimeException(
                "Response exception, Status: [503 SERVICE_UNAVAILABLE], Body:[" + BODY + "]"))).isEqualTo(503);
        assertThat(ProviderErrorSummary.upstreamStatus(new TransientAiException("429 - " + BODY))).isEqualTo(429);
        assertThat(ProviderErrorSummary.upstreamStatus(new RuntimeException(BODY + " HTTP 500 - x"))).isEqualTo(-1);

        RuntimeException deep = new RuntimeException(BODY);
        for (int i = 0; i < 20; i++) {
            deep = new RuntimeException(BODY, deep);
        }
        String summary = ProviderErrorSummary.of(deep);
        assertThat(summary).doesNotContain("CANARY").endsWith(" <- ...");
    }
}
