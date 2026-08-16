package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Classifies a conversation into one of four task types used as the bandit arm-key suffix.
 *
 * <p>Classification is purely regex-based on the last user message — fast, zero-cost, and
 * good enough for Week 8 Thompson Sampling where task segregation prevents a coding-heavy
 * tenant from biasing the sampler for chat-heavy use cases.
 *
 * <p>Week 9 (LinUCB) will replace or supplement this with an embedding-based classifier
 * using the pre-loaded MiniLM model already in the gateway.
 *
 * <h2>Task types</h2>
 * <ul>
 *   <li>{@code code}      — programming, debugging, SQL, scripts</li>
 *   <li>{@code summarize} — summarisation, TL;DR, overviews</li>
 *   <li>{@code extract}   — structured extraction, listing facts</li>
 *   <li>{@code chat}      — everything else (the safe default)</li>
 * </ul>
 */
public final class TaskTypeClassifier {

    private static final Pattern CODE_PAT = Pattern.compile(
            "(?i)\\b(write|fix|debug|explain|refactor|implement|function|class|code|program"
                    + "|script|sql|query|algorithm|method|test|lint)\\b");

    private static final Pattern SUMMARIZE_PAT = Pattern.compile(
            "(?i)\\b(summar\\w+|summary|tldr|tl;dr|brief|overview|key[ -]?points?|recap)\\b");

    private static final Pattern EXTRACT_PAT = Pattern.compile(
            "(?i)\\b(extract|parse|pull out|list all|find all|identify all|what are the"
                    + "|give me all|enumerate|pick out)\\b");

    private TaskTypeClassifier() {}

    /**
     * Returns one of {@code "code"}, {@code "summarize"}, {@code "extract"}, {@code "chat"}.
     * Checks are applied in priority order; first match wins.
     */
    public static String classify(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return "chat";
        }
        // Operate on the last user message — the most specific signal about what the user wants.
        String text = messages.stream()
                .filter(m -> "user".equals(m.role()))
                .map(ChatMessage::content)
                .filter(c -> c != null && !c.isBlank())
                .reduce((first, second) -> second)   // take the last
                .orElse("");

        if (CODE_PAT.matcher(text).find())      return "code";
        if (SUMMARIZE_PAT.matcher(text).find()) return "summarize";
        if (EXTRACT_PAT.matcher(text).find())   return "extract";
        return "chat";
    }

    /**
     * Estimates the total token count of a message list using the 4-chars-per-token heuristic.
     * Returns at least 1 to keep {@code Math.log} well-defined.
     */
    public static int estimateTokens(List<ChatMessage> messages) {
        if (messages == null) return 1;
        int chars = 0;
        for (ChatMessage m : messages) {
            if (m.content() != null) chars += m.content().length();
        }
        return Math.max(1, chars / 4);
    }
}
