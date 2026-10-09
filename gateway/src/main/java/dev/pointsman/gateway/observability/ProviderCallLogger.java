package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Structured audit logger for LLM provider calls.
 *
 * <p>Each log line uses a consistent key=value format so it can be parsed by
 * Prometheus Loki / ELK without custom grok patterns:
 * <pre>
 *   event=llm_request  model=gpt-4o-mini   messages=3
 *   event=llm_response model=gpt-4o-mini   latency_ms=812  tokens_prompt=30  tokens_completion=64
 * </pre>
 *
 * <p>Prompt <em>content</em> is intentionally NOT logged (GDPR / PII risk).
 * Only structural metadata (model, message count, token counts, latency) is recorded.
 */
@Component
public class ProviderCallLogger {

    private static final Logger log = LoggerFactory.getLogger("dev.pointsman.gateway.audit");

    public void logRequest(ChatCompletionRequest req) {
        log.info("event=llm_request  model={}  messages={}  streaming={}",
                req.model(), req.messages().size(), req.isStreaming());
    }

    public void logResponse(ChatCompletionRequest req,
                            ChatCompletionResponse resp,
                            long elapsedMs) {
        int promptTokens = 0, completionTokens = 0;
        if (resp.usage() != null) {
            promptTokens     = resp.usage().promptTokens();
            completionTokens = resp.usage().completionTokens();
        }
        log.info("event=llm_response  model={}  latency_ms={}  tokens_prompt={}  tokens_completion={}",
                req.model(), elapsedMs, promptTokens, completionTokens);
    }

    public void logStreamStart(ChatCompletionRequest req) {
        log.info("event=llm_stream_start  model={}  messages={}", req.model(), req.messages().size());
    }

    public void logStreamEnd(ChatCompletionRequest req, long elapsedMs, int chunksEmitted) {
        log.info("event=llm_stream_end  model={}  latency_ms={}  chunks={}",
                req.model(), elapsedMs, chunksEmitted);
    }

    /**
     * The failure as its {@link dev.pointsman.gateway.exception.ProviderErrorSummary} - class, status,
     * category - never its message: a provider exception's message is the provider's error body, which
     * can echo the prompt or a credential. Taking the THROWABLE (not a string) is the point: no caller
     * can hand this method a raw message.
     */
    public void logError(ChatCompletionRequest req, String provider, Throwable failure) {
        log.warn("event=llm_error  model={}  provider={}  error=\"{}\"",
                req.model(), provider, dev.pointsman.gateway.exception.ProviderErrorSummary.of(failure));
    }
}
