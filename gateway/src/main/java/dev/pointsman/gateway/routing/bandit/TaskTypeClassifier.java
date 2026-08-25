package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.InvalidRouteDirectiveException;

import java.util.List;
import java.util.Locale;
import java.util.Set;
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
     * The CLOSED task-type vocabulary the {@code X-Task-Type} hint accepts: the classifier's four
     * plus {@code reasoning}, which the classifier never emits (no regex can see "this needs
     * thinking") and exists precisely because the measured per-task split the bandit should learn
     * - one model matching a frontier model on GSM8K at a fraction of the cost while trailing it
     * badly on MMLU - is a reasoning split the four content categories cannot name.
     *
     * <p>CLOSED because the value becomes the bandit sampling-key suffix, and the learner
     * materializes state per key: {@code ThompsonRegistry} creates a sampler for any unseen key
     * on first reward (setdefault), persists it to the store, and republishes EVERY key in the
     * {@code /policy/parameters} document the gateway polls and holds in memory. An open
     * vocabulary would hand callers control of that cardinality - unbounded learner memory,
     * store rows, and parameter-payload growth on a 10s poll. Growing this set is a code change,
     * the same contract as the quirk set.
     */
    static final Set<String> HINT_VOCABULARY = Set.of("code", "summarize", "extract", "chat", "reasoning");

    /**
     * Parses the {@code X-Task-Type} header: null/blank means no hint (the classifier decides),
     * a legal value (case-insensitive) is normalized, and an unknown value 400s loudly - the
     * X-Route-Mode contract (REQ-S9-09): a silently ignored typo that quietly pools "reasonning"
     * traffic into the chat posterior is worse than a 400 the developer sees immediately.
     */
    public static String parseHint(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String value = header.strip().toLowerCase(Locale.ROOT);
        if (!HINT_VOCABULARY.contains(value)) {
            throw InvalidRouteDirectiveException.taskType(header.strip());
        }
        return value;
    }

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
