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

    /** Max char accesses per match before declaring probable ReDoS (bounds runaway backtracking). */
    public static final long DEFAULT_BUDGET = 5_000_000L;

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
            }
        }
        return -1;
    }
}
