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

    /**
     * The default output size, reserved when {@code max_tokens} is absent AND sent to the one
     * provider that requires a cap (Anthropic) in that case, so what is reserved is what is
     * allowed. The shipped default moved from 512 to 4096 when that agreement was made: 512 was
     * the number Anthropic answers were allowed to exceed eightfold, and the recorded rationale
     * for this knob ("over-estimating is the safe direction for an admission gate") points the
     * other way. A request that omits max_tokens now reserves 4096 up front and is reconciled to
     * its true usage at the exit, exactly as before; a caller who wants a smaller reservation
     * sends max_tokens.
     */
    public TokenEstimator(@Value("${pointsman.ratelimit.tpm.default-output-estimate:4096}") int defaultOutputTokens) {
        this.defaultOutputTokens = defaultOutputTokens;
    }

    /** The assumed output size when max_tokens is absent, for projections that must not restate
     *  the default. This is the number TPM admission actually reserves with. */
    public int defaultOutputTokens() {
        return defaultOutputTokens;
    }

    public long estimate(ChatCompletionRequest request) {
        return promptEstimate(request) + outputEstimate(request);
    }

    /**
     * THE one accounting result for a request (September 2026 review). Everything that must agree
     * about a request's size reads this, rather than each recomputing a number from whichever
     * inputs it happened to know about: before this existed the context filter counted message
     * text and the reservation counted text plus tool definitions, and on a tool-heavy request
     * they differed threefold.
     *
     * <p>The kind is ESTIMATE and says so. It covers TEXT and TOOLS; it does not cover the
     * provider's per-message framing, and it does not cover images beyond the text beside them.
     * Both omissions are under-counts, which is the unsafe direction, and both are named here
     * rather than left for a reader to discover. Making this EXACT_FOR_TOKENIZER is the next
     * change and is deliberately not this one.
     */
    public TokenAccount account(ChatCompletionRequest request) {
        return new TokenAccount(promptEstimate(request), outputEstimate(request),
                request.maxTokens() != null,
                TokenAccount.Kind.ESTIMATE,
                java.util.Set.of(TokenAccount.Component.TEXT, TokenAccount.Component.TOOLS),
                "chars/" + RequestProfile.charsPerToken());
    }

    /** The counted-prompt half of {@link #estimate} — needed separately for per-model input pricing. */
    public long promptEstimate(ChatCompletionRequest request) {
        return RequestProfile.of(request).estimatedTokens() + toolDefinitionTokens(request);
    }

    /**
     * T-3: TOOL DEFINITIONS ARE PROMPT TOKENS, and they were counted as zero.
     *
     * <p>{@code RequestProfile} counts message content, and a tool definition is not message
     * content — but the provider bills it as input all the same, and a realistic five-function
     * array is 500 to 2,000 tokens riding along on EVERY turn of an agent loop. Counted as zero,
     * TPM admission and the budget pre-check both under-reserved by that much on exactly the
     * traffic shape most likely to run hot.
     *
     * <p>The same proxy failure as the streamed-tool-call billing bug: an input derived from a
     * field that stopped covering what it used to. This is its request-side sibling.
     *
     * <p>It does not need to be ACCURATE. It needs to not be zero — the post-call reconcile
     * corrects the reservation against the provider's real usage at the exit, as it already does
     * for everything else. Same 4-chars/token heuristic the rest of the estimate uses, so it is
     * wrong in the same direction and by the same order as its neighbour rather than in a new way.
     *
     * <p>Deliberately NOT added to {@link RequestProfile}: that record's token count also feeds
     * routing-mode inference, so counting tools there would quietly push every tool-bearing
     * request toward QUALITY routing. Changing what the router picks is not what this ruling asked
     * for.
     */
    private static long toolDefinitionTokens(ChatCompletionRequest request) {
        if (request.tools() == null || request.tools().isEmpty()) {
            return 0L;
        }
        long chars = 0L;
        for (var tool : request.tools()) {
            if (tool.type() != null) {
                chars += tool.type().length();
            }
            var fn = tool.function();
            if (fn != null) {
                chars += fn.name() == null ? 0 : fn.name().length();
                chars += fn.description() == null ? 0 : fn.description().length();
                chars += fn.parameters() == null ? 0 : fn.parameters().toString().length();
            }
        }
        if (request.toolChoice() != null) {
            chars += request.toolChoice().toString().length();
        }
        // The SAME divisor RequestProfile uses (pointsman.estimate.chars-per-token): the ruling above
        // needs the two counts wrong in the same direction, so there is one number, not two.
        return Math.max(1L, chars / (long) RequestProfile.charsPerToken());   // never zero once a tool was offered
    }

    /** The output half of {@link #estimate}: the caller's {@code max_tokens} cap, or the configured default. */
    public long outputEstimate(ChatCompletionRequest request) {
        return request.maxTokens() != null ? request.maxTokens() : defaultOutputTokens;
    }
}
