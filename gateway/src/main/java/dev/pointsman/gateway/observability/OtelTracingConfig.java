package dev.pointsman.gateway.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.handler.TracingObservationHandler;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;

import java.nio.charset.StandardCharsets;

import reactor.core.publisher.Hooks;

/**
 * The OTel trace layer's gateway-side configuration (docs/project/design/observability-model.md). Boot's tracing
 * autoconfig owns the pipeline (BatchSpanProcessor, OTLP exporter, W3C propagation, sampler) — this
 * class only adds what Boot cannot know:
 *
 * <ul>
 *   <li><b>Reactor context propagation</b> for the streaming path: {@code
 *       Hooks.enableAutomaticContextPropagation()} carries the observation/trace context across the
 *       SSE thread hop — the tracing twin of the MDC snapshot/restore discipline invariant #3
 *       already enforces in {@code buildSseEmitter} (belt and braces: both are on).</li>
 *   <li><b>Capped content capture</b> ({@code pointsman.observability.otel.capture-content=true} only):
 *       prompt/completion content logged trace-correlated and BYTE-CAPPED. Spring AI's own
 *       {@code log-prompt}/{@code log-completion} handlers log uncapped, which is why they are
 *       pinned false in application.yml and this is the one governed path. Default (false) stores
 *       NO content on any signal — the ProviderCallLogger rule, and the upstream OTel GenAI
 *       default.</li>
 * </ul>
 *
 * <p>The whole class is absent when {@code pointsman.observability.otel.enabled=false} (the test
 * profile, and the overhead benchmark's "off" arm) — no hooks, no handlers, no exporter, no Tracer.
 */
@Configuration
@ConditionalOnProperty(name = "pointsman.observability.otel.enabled", havingValue = "true")
public class OtelTracingConfig {

    private static final Logger log = LoggerFactory.getLogger(OtelTracingConfig.class);

    /**
     * Drops Spring Security's per-request observations ({@code spring.security.filterchains},
     * {@code spring.security.authorizations}, "secured request" — three-plus spans on EVERY
     * request). Two reasons: they are pure noise in an LLM-gateway waterfall, and the innermost
     * one would otherwise be the "current span" at the controller, so request-level enrichment
     * (pointsman.cost.usd, TTFT) would land on a security span instead of the server span. Our own
     * {@code auth} span carries the auth outcome instead.
     */
    @Bean
    io.micrometer.observation.ObservationPredicate noSpringSecurityObservations() {
        return (name, context) -> !name.startsWith("spring.security");
    }

    @PostConstruct
    void enableReactorContextPropagation() {
        // Trace context survives the reactive streaming hop (subscribe on the request thread,
        // chunks on netty/reactor threads) without manual capture in every operator. MDC still
        // uses the explicit snapshot/restore in buildSseEmitter — the two disciplines coexist.
        Hooks.enableAutomaticContextPropagation();
        log.info("OTel tracing ON — Reactor automatic context propagation enabled "
                + "(streaming spans keep their trace across the SSE thread hop)");
    }

    /**
     * Content capture, byte-capped — only when the operator flips the ONE content flag.
     */
    @Configuration
    @ConditionalOnProperty(name = "pointsman.observability.otel.capture-content", havingValue = "true")
    static class ContentCaptureConfig {

        @Bean
        CappedContentLoggingHandler cappedContentLoggingHandler(
                @Value("${pointsman.observability.otel.capture-content-max-bytes:2048}") int maxBytes) {
            log.warn("pointsman.observability.otel.capture-content=true — prompt/completion content WILL "
                    + "be logged (byte-capped at {}). Flip it back off outside debugging windows.",
                    maxBytes);
            return new CappedContentLoggingHandler(maxBytes);
        }
    }

    /**
     * Logs prompt + completion content for every ChatModel observation, capped at {@code maxBytes}
     * (UTF-8) per side and stamped with the observation's traceId so the log line deep-links to its
     * trace — replaces Spring AI's uncapped {@code ChatModelPromptContentObservationHandler} /
     * {@code ChatModelCompletionObservationHandler} pair.
     */
    public static final class CappedContentLoggingHandler
            implements ObservationHandler<ChatModelObservationContext> {

        private static final Logger content = LoggerFactory.getLogger("pointsman.content-capture");

        public int configuredMaxBytes() { return maxBytes; }
        private final int maxBytes;

        CappedContentLoggingHandler(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof ChatModelObservationContext;
        }

        @Override
        public void onStop(ChatModelObservationContext context) {
            try {
                content.info("[trace={}] prompt: {}", traceId(context), cap(promptText(context)));
                content.info("[trace={}] completion: {}", traceId(context), cap(completionText(context)));
            } catch (Exception e) {
                // Telemetry must never fail the request — capture is best-effort by construction.
                content.debug("content capture failed (non-fatal): {}", e.toString());
            }
        }

        private static String promptText(ChatModelObservationContext context) {
            if (context.getRequest() == null || context.getRequest().getInstructions() == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (Message m : context.getRequest().getInstructions()) {
                sb.append(m.getMessageType()).append(": ").append(m.getText()).append('\n');
            }
            return sb.toString();
        }

        private static String completionText(ChatModelObservationContext context) {
            if (context.getResponse() == null || context.getResponse().getResults() == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (Generation g : context.getResponse().getResults()) {
                if (g.getOutput() != null && g.getOutput().getText() != null) {
                    sb.append(g.getOutput().getText());
                }
            }
            return sb.toString();
        }

        /** The observation's traceId (set by the tracing handler before us), or blank. */
        private static String traceId(ChatModelObservationContext context) {
            TracingObservationHandler.TracingContext tracing =
                    context.get(TracingObservationHandler.TracingContext.class);
            return tracing != null && tracing.getSpan() != null
                    ? tracing.getSpan().context().traceId() : "";
        }

        private String cap(String text) {
            if (text == null) {
                return "";
            }
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (bytes.length <= maxBytes) {
                return text;
            }
            String truncated = new String(bytes, 0, maxBytes, StandardCharsets.UTF_8);
            return truncated + "…[capped at " + maxBytes + " bytes of " + bytes.length + "]";
        }
    }
}
