package dev.pointsman.gateway.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.observability.ProviderCallLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 2a security guard — no full secret in logs (review §G-3: CVE-2024-9606 masked only 5 chars;
 * CVE-2025-0330 leaked keys in a settings parse). The audit logger records model + message COUNT, never
 * request content or keys, so a secret carried in a prompt or surfaced on an error path must be ABSENT from
 * the captured audit log.
 *
 * <p><b>Sink-mutation (reintroduce the leak → red):</b> make {@link ProviderCallLogger#logRequest} include
 * the message content (or {@code logError} echo the raw provider payload) and this reddens on the secret.
 * The full error-path guard, through the real gateway, is {@code ProviderErrorBodyLogRedactionTest}.
 */
@Tag("security-guard")
class SecretInLogsGuardTest {

    private static final String SECRET = "pointsman_live_deadbeef_deadbeefdeadbeefdeadbeefdeadbeefcafebabe";

    private final ProviderCallLogger logger = new ProviderCallLogger();
    private Logger auditLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attach() {
        auditLogger = (Logger) LoggerFactory.getLogger("dev.pointsman.gateway.audit");
        appender = new ListAppender<>();
        appender.start();
        auditLogger.addAppender(appender);
        auditLogger.setLevel(Level.ALL);
    }

    @AfterEach
    void detach() {
        auditLogger.detachAppender(appender);
    }

    @Test
    void aSecretInThePromptContentNeverReachesTheAuditLog() {
        // A key-shaped secret carried in the prompt content — the audit logger records model + message
        // COUNT, never the content, so the secret must be absent.
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini", List.of(new ChatMessage("user", "my key is " + SECRET)), 64, null, false);

        logger.logRequest(req);                                        // the prompt-content path
        logger.logResponse(req, response(), 12L);                      // the response path
        // An error whose provider body echoes the secret: logError takes the throwable and logs only
        // its allowlisted summary, so the secret is absent here too.
        logger.logError(req, "openai", new org.springframework.ai.retry.TransientAiException(
                "HTTP 500 - upstream echoed: " + SECRET));

        String allLines = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
        assertThat(appender.list).as("audit events were emitted").isNotEmpty();
        assertThat(allLines)
                .as("G-3: the prompt content (and any key inside it) is omitted from the audit log")
                .doesNotContain(SECRET);
    }

    private static dev.pointsman.gateway.api.dto.ChatCompletionResponse response() {
        return new dev.pointsman.gateway.api.dto.ChatCompletionResponse(
                "id-1", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new dev.pointsman.gateway.api.dto.ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")),
                new dev.pointsman.gateway.api.dto.Usage(5, 7, 12));
    }
}
