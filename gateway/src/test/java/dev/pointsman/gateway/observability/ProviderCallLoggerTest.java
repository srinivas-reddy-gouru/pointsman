package dev.pointsman.gateway.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.pointsman.gateway.api.dto.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ProviderCallLogger}.
 *
 * <p>Uses Logback's {@link ListAppender} to capture log events produced by the
 * {@code dev.pointsman.gateway.audit} logger and assert on their content without
 * touching external infrastructure.
 */
class ProviderCallLoggerTest {

    private final ProviderCallLogger logger = new ProviderCallLogger();

    private Logger             auditLogger;
    private ListAppender<ILoggingEvent> listAppender;

    private static final ChatCompletionRequest REQUEST = new ChatCompletionRequest(
            "gpt-4o-mini",
            List.of(new ChatMessage("user", "Hello"), new ChatMessage("assistant", "Hi")),
            null, null, false
    );

    private static final ChatCompletionResponse RESPONSE = new ChatCompletionResponse(
            "id-test", "chat.completion", 1700000000L, "gpt-4o-mini",
            List.of(new ChatChoice(0, new ChatMessage("assistant", "Hi there"), "stop")),
            new Usage(10, 5, 15)
    );

    @BeforeEach
    void attachListAppender() {
        auditLogger = (Logger) LoggerFactory.getLogger("dev.pointsman.gateway.audit");
        listAppender = new ListAppender<>();
        listAppender.start();
        auditLogger.addAppender(listAppender);
        auditLogger.setLevel(Level.ALL);
    }

    @AfterEach
    void detachListAppender() {
        auditLogger.detachAppender(listAppender);
    }

    // ── logRequest ────────────────────────────────────────────────────────────

    @Test
    void logRequestEmitsEventWithModelAndMessageCount() {
        logger.logRequest(REQUEST);

        assertThat(listAppender.list).hasSize(1);
        String msg = listAppender.list.get(0).getFormattedMessage();
        assertThat(msg).contains("llm_request")
                       .contains("gpt-4o-mini")
                       .contains("2");          // 2 messages
    }

    @Test
    void logRequestIncludesStreamingFlag() {
        logger.logRequest(REQUEST);   // stream=false

        String msg = listAppender.list.get(0).getFormattedMessage();
        assertThat(msg).contains("false");
    }

    // ── logResponse ───────────────────────────────────────────────────────────

    @Test
    void logResponseEmitsEventWithLatencyAndTokenCounts() {
        logger.logResponse(REQUEST, RESPONSE, 812L);

        assertThat(listAppender.list).hasSize(1);
        String msg = listAppender.list.get(0).getFormattedMessage();
        assertThat(msg).contains("llm_response")
                       .contains("gpt-4o-mini")
                       .contains("812")         // latency_ms
                       .contains("10")          // prompt tokens
                       .contains("5");          // completion tokens
    }

    @Test
    void logResponseWithNullUsageDoesNotThrow() {
        var noUsageResp = new ChatCompletionResponse(
                "id-x", "chat.completion", 1700000000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Hi"), "stop")),
                null
        );

        logger.logResponse(REQUEST, noUsageResp, 100L);

        assertThat(listAppender.list).hasSize(1);
        // tokens should default to 0 (no exception thrown)
        assertThat(listAppender.list.get(0).getFormattedMessage()).contains("0");
    }

    // ── logStreamStart ────────────────────────────────────────────────────────

    @Test
    void logStreamStartEmitsEventWithModelAndMessageCount() {
        logger.logStreamStart(REQUEST);

        assertThat(listAppender.list).hasSize(1);
        String msg = listAppender.list.get(0).getFormattedMessage();
        assertThat(msg).contains("llm_stream_start")
                       .contains("gpt-4o-mini")
                       .contains("2");
    }

    // ── logStreamEnd ──────────────────────────────────────────────────────────

    @Test
    void logStreamEndEmitsEventWithLatencyAndChunkCount() {
        logger.logStreamEnd(REQUEST, 1_250L, 42);

        assertThat(listAppender.list).hasSize(1);
        String msg = listAppender.list.get(0).getFormattedMessage();
        assertThat(msg).contains("llm_stream_end")
                       .contains("1250")
                       .contains("42");
    }

    // ── logError ─────────────────────────────────────────────────────────────

    @Test
    void logErrorEmitsWarnLevelEventWithProviderAndTheAllowlistedSummary() {
        logger.logError(REQUEST, "openai", new dev.pointsman.gateway.exception.RateLimitException(
                "openai", "gpt-4o-mini", new org.springframework.ai.retry.TransientAiException(
                        "HTTP 429 - provider body that echoes the prompt")));

        assertThat(listAppender.list).hasSize(1);
        var event = listAppender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getFormattedMessage())
                .contains("llm_error")
                .contains("openai")
                .contains("RateLimitException").contains("status=429").contains("upstream_status=429")
                .doesNotContain("provider body that echoes the prompt");
        assertThat(event.getThrowableProxy()).as("the throwable is never attached").isNull();
    }

    @Test
    void logErrorIncludesModelFromRequest() {
        logger.logError(REQUEST, "anthropic", new IllegalStateException("overloaded"));

        String msg = listAppender.list.get(0).getFormattedMessage();
        assertThat(msg).contains("gpt-4o-mini");
    }
}
