package io.illg.gateway.ratelimit;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.routing.RequestProfile;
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

    public TokenEstimator(@Value("${illg.ratelimit.tpm.default-output-estimate:512}") int defaultOutputTokens) {
        this.defaultOutputTokens = defaultOutputTokens;
    }

    public long estimate(ChatCompletionRequest request) {
        long promptTokens = RequestProfile.of(request).estimatedTokens();   // counted from message content
        long outputTokens = request.maxTokens() != null ? request.maxTokens() : defaultOutputTokens;
        return promptTokens + outputTokens;
    }
}
