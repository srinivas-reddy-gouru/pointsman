package dev.pointsman.gateway.guardrail.detect;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Shared helper for operator-supplied regex rules: compile-at-startup (invalid patterns logged &
 * skipped) and ReDoS-guarded matching against a {@link BoundedCharSequence}. Used by the input
 * {@code blocked-pattern} and output {@code response-blocked-pattern} guardrails.
 */
public final class RegexScan {

    private static final Logger log = LoggerFactory.getLogger(RegexScan.class);

    /** Shipped max char accesses per match before declaring probable ReDoS (bounds runaway
     *  backtracking). Configurable as {@code pointsman.guardrails.regex-budget-chars} since
     *  2026-09-02; both regex rules read it. */
    public static final long DEFAULT_BUDGET = 5_000_000L;

    /** A budget under one would skip every pattern on every message: refused at boot. */
    public static long checkedBudget(long budget) {
        if (budget < 1) {
            throw new IllegalArgumentException("pointsman.guardrails.regex-budget-chars must be positive, was " + budget);
        }
        return budget;
    }

    private RegexScan() { }

    /** Compile each regex; an invalid one is logged under {@code who} and skipped (not fatal). */
    public static List<Pattern> compile(List<String> raw, String who) {
        List<Pattern> compiled = new ArrayList<>();
        for (String r : raw) {
            try {
                compiled.add(Pattern.compile(r));
            } catch (PatternSyntaxException e) {
                log.warn("{}: skipping invalid regex {}: {}", who, r, e.getMessage());
            }
        }
        return List.copyOf(compiled);
    }

    /**
     * @return the index of the first pattern that matches {@code text}, or {@code -1} if none. A
     *         pattern that trips the ReDoS budget is skipped (fail-open for that pattern).
     */
    public static int firstMatch(List<Pattern> patterns, String text, long budget) {
        return firstMatch(patterns, text, budget, i -> { });
    }

    /**
     * As above, and every aborted pattern is REPORTED to {@code onAbort} with its index. The
     * skip is fail-open for that pattern; until 2026-09-03 it was a WARN line and nothing else,
     * so a rule silently un-enforced on long inputs looked like a rule with nothing to block.
     * A degraded answer is a counted answer: the rules count it.
     */
    public static int firstMatch(List<Pattern> patterns, String text, long budget,
                                 java.util.function.IntConsumer onAbort) {
        if (text == null || text.isEmpty() || patterns.isEmpty()) {
            return -1;
        }
        BoundedCharSequence seq = new BoundedCharSequence(text, budget);
        for (int i = 0; i < patterns.size(); i++) {
            try {
                if (patterns.get(i).matcher(seq).find()) {
                    return i;
                }
            } catch (BoundedCharSequence.ReDoSAbortedException e) {
                log.warn("regex #{} aborted (possible ReDoS), skipping", i);
                onAbort.accept(i);
            }
        }
        return -1;
    }
}
