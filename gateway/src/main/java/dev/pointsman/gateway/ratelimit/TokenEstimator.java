package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.routing.RequestProfile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The pre-call TPM/budget token estimate — deliberately <b>not a constant</b>. It is the counted prompt
 * tokens (the 4-chars/token heuristic, reused from {@link RequestProfile}) plus the caller's declared
 * {@code max_tokens} output cap, falling back to a configured default only when {@code max_tokens} is
 * absent. So a big prompt or a big requested output reserves proportionally and the pre-call TPM check has
 * real teeth; the post-call reconcile then corrects the reservation to the true usage.
 */
@Component
public class TokenEstimator {

    private final int defaultOutputTokens;

    public TokenEstimator(@Value("${pointsman.ratelimit.tpm.default-output-estimate:512}") int defaultOutputTokens) {
        this.defaultOutputTokens = defaultOutputTokens;
    }

    public long estimate(ChatCompletionRequest request) {
        return promptEstimate(request) + outputEstimate(request);
    }

    /** The counted-prompt half of {@link #estimate} — needed separately for per-model input pricing. */
    public long promptEstimate(ChatCompletionRequest request) {
        return RequestProfile.of(request).estimatedTokens();   // counted from message content
    }

    /** The output half of {@link #estimate}: the caller's {@code max_tokens} cap, or the configured default. */
    public long outputEstimate(ChatCompletionRequest request) {
        return request.maxTokens() != null ? request.maxTokens() : defaultOutputTokens;
    }
}
