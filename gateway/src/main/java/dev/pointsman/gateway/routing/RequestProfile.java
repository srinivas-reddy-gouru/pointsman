package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;

import java.util.List;

/**
 * Lightweight request signals extracted from a {@link ChatCompletionRequest}, used by the
 * smart-routing path to infer a {@link RoutingMode} when the caller provides no model.
 *
 * <p>All analysis is O(message-count) with no external calls. The bandit (Step 6) will
 * consume the same fields as the contextual feature vector for LinUCB.
 *
 * <h3>Token estimation</h3>
 * Uses the well-established 4-chars-per-token heuristic. Good enough for tier selection;
 * the bandit refines the mapping over time.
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

    private static final int QUALITY_TOKEN_THRESHOLD  = 2000;
    private static final int QUALITY_MSG_THRESHOLD    = 6;
    private static final int BALANCED_TOKEN_THRESHOLD = 500;
    private static final int BALANCED_MSG_THRESHOLD   = 3;

    /** Builds a profile from the request without any external calls or IO. */
    public static RequestProfile of(ChatCompletionRequest request) {
        List<ChatMessage> messages = request.messages() != null ? request.messages() : List.of();

        int totalChars = messages.stream()
                .mapToInt(m -> m.content() != null ? m.content().length() : 0)
                .sum();
        int estimatedTokens = Math.max(1, totalChars / 4);
        int messageCount    = messages.size();
        boolean hasSystem   = messages.stream().anyMatch(m -> "system".equalsIgnoreCase(m.role()));
        boolean hasImages   = messages.stream().anyMatch(ChatMessage::hasImage);

        return new RequestProfile(estimatedTokens, messageCount, hasSystem, hasImages,
                infer(estimatedTokens, messageCount, hasSystem, hasImages));
    }

    private static RoutingMode infer(int tokens, int msgs, boolean hasSystem, boolean hasImages) {
        if (hasImages) return RoutingMode.QUALITY;
        if (tokens >= QUALITY_TOKEN_THRESHOLD || msgs >= QUALITY_MSG_THRESHOLD) return RoutingMode.QUALITY;
        if (tokens >= BALANCED_TOKEN_THRESHOLD || msgs >= BALANCED_MSG_THRESHOLD || hasSystem) return RoutingMode.BALANCED;
        return RoutingMode.COST;
    }
}
