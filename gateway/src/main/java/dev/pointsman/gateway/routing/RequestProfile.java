package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;

import java.util.List;

/**
 * Lightweight request signals extracted from a {@link ChatCompletionRequest}, used by the
 * smart-routing path to infer a {@link RoutingMode} when the caller provides no model.
 *
 * <p>All analysis is O(message-count) with no external calls. The shipped contextual sampler
 * ({@code LinTSStrategy}, Linear Thompson Sampling - LinUCB was never implemented here) builds
 * its own feature vector from the same kind of signals (task type, log prompt tokens).
 *
 * <h3>Token estimation</h3>
 * Uses the well-established 4-chars-per-token heuristic ({@code pointsman.estimate.chars-per-token},
 * see {@link Heuristics}). Good enough for tier selection; the bandit refines the mapping over time.
 *
 * <h3>Mode inference thresholds (rationale)</h3>
 * <ul>
 *   <li>{@code hasImages} → QUALITY: multimodal requests need a vision-capable model.</li>
 *   <li>{@code tokens ≥ 2000 || messages ≥ 6} → QUALITY: long context or deep conversation
 *       signals a complex task where quality matters more than cost.</li>
 *   <li>{@code tokens ≥ 500 || messages ≥ 3 || hasSystem} → BALANCED: medium task; a system
 *       prompt indicates a structured/agent use-case that benefits from a mid-tier model.</li>
 *   <li>Everything else → COST: short, simple, single-turn; any capable model is fine.</li>
 * </ul>
 */
public record RequestProfile(
        int estimatedTokens,
        int messageCount,
        boolean hasSystemPrompt,
        boolean hasImages,
        RoutingMode suggestedMode
) {

    /**
     * The numbers the static factory reads: the chars-per-token divisor and the two smart-routing
     * lines (quality, balanced), each a token coordinate OR a message coordinate.
     *
     * <p>Lifted from four private constants and a literal {@code / 4} on 2026-09-02. They were
     * buried for months; the rationale in the class javadoc is the only reasoning on record for
     * them, and none of the five values was ever measured. Lifting changes no default: the
     * {@link #DEFAULTS} are exactly the constants they replace, and
     * {@code RequestHeuristicsTest} pins them by value.
     *
     * <p>The divisor is ONE setting with several readers - this factory, the estimator's
     * tool-definition twin ({@code TokenEstimator}), the LinTS prompt-length feature
     * ({@code TaskTypeClassifier}) and the streamed-completion charge ({@code StreamAccumulator})
     * - because the estimator's ruling requires message tokens and tool tokens to be wrong in
     * the same direction. {@code HostedTextEmbedder} keeps its own divisor: that one bounds the
     * EMBEDDING provider's window, a different tokenizer, and is not this number.
     *
     * <p>A balanced line above its quality line would make BALANCED unreachable; refused here
     * rather than silently ordered, so a misconfiguration fails the boot instead of the router.
     */
    public record Heuristics(int charsPerToken,
                             int qualityTokenThreshold, int qualityMessageThreshold,
                             int balancedTokenThreshold, int balancedMessageThreshold) {
        public static final Heuristics DEFAULTS = new Heuristics(4, 2000, 6, 500, 3);

        public Heuristics {
            if (charsPerToken < 1) throw new IllegalArgumentException(
                    "pointsman.estimate.chars-per-token must be at least 1, was " + charsPerToken);
            if (qualityTokenThreshold < 1 || qualityMessageThreshold < 1
                    || balancedTokenThreshold < 1 || balancedMessageThreshold < 1) {
                throw new IllegalArgumentException("pointsman.routing.smart.* thresholds must be at "
                        + "least 1: quality " + qualityTokenThreshold + " tokens / "
                        + qualityMessageThreshold + " messages, balanced " + balancedTokenThreshold
                        + " tokens / " + balancedMessageThreshold + " messages");
            }
            if (balancedTokenThreshold > qualityTokenThreshold
                    || balancedMessageThreshold > qualityMessageThreshold) {
                throw new IllegalArgumentException("pointsman.routing.smart.*: the balanced line must "
                        + "not sit above the quality line (balanced " + balancedTokenThreshold
                        + " tokens / " + balancedMessageThreshold + " messages, quality "
                        + qualityTokenThreshold + " tokens / " + qualityMessageThreshold
                        + " messages) - BALANCED would be unreachable");
            }
        }

        public Heuristics withCharsPerToken(int divisor) {
            return new Heuristics(divisor, qualityTokenThreshold, qualityMessageThreshold,
                    balancedTokenThreshold, balancedMessageThreshold);
        }
    }

    /**
     * Process-wide, set once at boot by {@link RequestHeuristics} and read by every caller of the
     * static factory. A static holder rather than a bean threaded through the six call sites
     * (controller, resolver, router, estimator and two filters) whose tests all build them by
     * hand; the trade is that a test which changes it must restore {@link Heuristics#DEFAULTS}.
     */
    private static volatile Heuristics active = Heuristics.DEFAULTS;

    /** Installs the heuristics the factory reads from now on. */
    public static void configure(Heuristics heuristics) {
        active = java.util.Objects.requireNonNull(heuristics, "heuristics");
    }

    public static Heuristics heuristics() {
        return active;
    }

    /** The one chars-per-token divisor, for the readers that must agree with this factory. */
    public static int charsPerToken() {
        return active.charsPerToken();
    }

    /** Builds a profile from the request without any external calls or IO. */
    public static RequestProfile of(ChatCompletionRequest request) {
        List<ChatMessage> messages = request.messages() != null ? request.messages() : List.of();

        int totalChars = messages.stream()
                .mapToInt(m -> m.content() != null ? m.content().length() : 0)
                .sum();
        Heuristics h = active;
        int estimatedTokens = Math.max(1, totalChars / h.charsPerToken());
        int messageCount    = messages.size();
        boolean hasSystem   = messages.stream().anyMatch(m -> "system".equalsIgnoreCase(m.role()));
        boolean hasImages   = messages.stream().anyMatch(ChatMessage::hasImage);

        return new RequestProfile(estimatedTokens, messageCount, hasSystem, hasImages,
                infer(h, estimatedTokens, messageCount, hasSystem, hasImages));
    }

    private static RoutingMode infer(Heuristics h, int tokens, int msgs, boolean hasSystem, boolean hasImages) {
        if (hasImages) return RoutingMode.QUALITY;
        if (tokens >= h.qualityTokenThreshold() || msgs >= h.qualityMessageThreshold()) return RoutingMode.QUALITY;
        if (tokens >= h.balancedTokenThreshold() || msgs >= h.balancedMessageThreshold() || hasSystem) return RoutingMode.BALANCED;
        return RoutingMode.COST;
    }
}
