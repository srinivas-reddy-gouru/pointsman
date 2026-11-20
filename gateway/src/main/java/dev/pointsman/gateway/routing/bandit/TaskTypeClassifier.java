package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.InvalidRouteDirectiveException;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Classifies a conversation into one of the four regex task types below, used as the bandit
 * arm-key suffix. The CLOSED vocabulary the {@code X-Task-Type} hint accepts
 * ({@link #HINT_VOCABULARY}) is six: these four plus the hint-only {@code reasoning} and
 * {@code knowledge}, which no regex produces.
 *
 * <p>Classification is purely regex-based on the last user message — fast, zero-cost, and
 * good enough for Week 8 Thompson Sampling where task segregation prevents a coding-heavy
 * tenant from biasing the sampler for chat-heavy use cases.
 *
 * <p>The shipped contextual sampler ({@code LinTSStrategy}, Linear Thompson Sampling - not
 * LinUCB) still keys on this classification; an embedding-based classifier over the MiniLM
 * model already in the gateway remains an option, not a shipped thing.
 *
 * <h2>Task types</h2>
 * <ul>
 *   <li>{@code code}      — programming, debugging, SQL, scripts</li>
 *   <li>{@code summarize} — summarisation, TL;DR, overviews</li>
 *   <li>{@code extract}   — structured extraction, listing facts</li>
 *   <li>{@code chat}      — everything else (the safe default)</li>
 *   <li>{@code reasoning}, {@code knowledge} - hint-only: legal {@code X-Task-Type} values that
 *       {@link #classify} never returns (see {@link #HINT_VOCABULARY})</li>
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
     * plus TWO hint-only values, both added because a measured split existed that the four
     * content categories could not name and no regex could ever see.
     *
     * <p>{@code reasoning} - one model matching a frontier model on GSM8K at a fraction of the
     * cost while trailing it badly on MMLU. No regex can see "this needs thinking".
     *
     * <p>{@code knowledge} - BROAD FACTUAL RECALL, answering from what the model already knows:
     * closed-book subject questions, domain lookups, "which of these is true of X". Added
     * 2026-08-27 because the offline replay found MMLU and HellaSwag ranking two arms in
     * OPPOSITE orders (grok leads MMLU by 10 points over claude; claude leads HellaSwag by 2.7
     * over grok) while sharing the {@code chat} key, so the blended posterior reported neither
     * and the arm that was merely good at both and cheap won the average. The vocabulary could
     * not express the distinction the traffic contained, which is the only reason to grow it.
     *
     * <p><b>HellaSwag deliberately does NOT get a value.</b> Commonsense continuation - pick the
     * plausible next event - is generic plausible-continuation work, and {@code chat} is exactly
     * the catch-all for that. One new value splits the two suites, which is the whole
     * requirement; a second would be a value per benchmark, and this set is closed precisely so
     * that cannot happen. The test to apply to the next candidate is the one applied here: does
     * it name a KIND OF WORK a gateway sees, or a dataset someone benchmarked?
     *
     * <p>CLOSED because the value becomes the bandit sampling-key suffix, and the learner
     * materializes state per key: {@code ThompsonRegistry} creates a sampler for any unseen key
     * on first reward (setdefault), persists it to the store, and republishes EVERY key in the
     * {@code /policy/parameters} document the gateway polls and holds in memory. An open
     * vocabulary would hand callers control of that cardinality - unbounded learner memory,
     * store rows, and parameter-payload growth on a 10s poll. Growing this set is a code change,
     * the same contract as the quirk set.
     *
     * <p>Two lists have to agree: this set and the 400's menu in
     * {@code InvalidRouteDirectiveException.taskType}. M-MENU-MATCHES-VOCABULARY walks them
     * against each other in both directions, because adding a value is exactly when they drift
     * and a refusal whose menu omits a legal value is an announcement that is false about the
     * door it stands in front of.
     */
    static final Set<String> HINT_VOCABULARY = Set.of("code", "summarize", "extract", "chat",
            "reasoning", "knowledge");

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
     * Estimates the total token count of a message list using the shared chars-per-token
     * heuristic ({@code pointsman.estimate.chars-per-token}, the divisor {@code RequestProfile} reads).
     * Returns at least 1 to keep {@code Math.log} well-defined.
     */
    public static int estimateTokens(List<ChatMessage> messages) {
        if (messages == null) return 1;
        int chars = 0;
        for (ChatMessage m : messages) {
            if (m.content() != null) chars += m.content().length();
        }
        return Math.max(1, chars / dev.pointsman.gateway.routing.RequestProfile.charsPerToken());
    }
}
