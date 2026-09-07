package dev.pointsman.gateway.api.admin;

import java.util.ArrayList;
import java.util.List;

/**
 * Phase 3 seam — derives the CHANGED REGIONS of a dry-run transform: offsets into the
 * after-text where it differs from the before-text, so the panel can highlight what a mutator
 * actually did instead of leaving the operator to eyeball two strings.
 *
 * <h2>Why a diff, not the rules' own offsets</h2>
 * Rules do not expose match offsets, and the PII engine seam is DELIBERATELY not span-level
 * ({@code PiiEngine}'s javadoc records that cut-line: regex replacement is sequential per
 * pattern, and a collect-spans-then-replace rewrite could subtly differ). Any span computed by
 * re-implementing matching logic here would be the drift bug class this codebase keeps ruling
 * against. A diff of the two texts the walk already holds CANNOT drift from what the mutator
 * did — the claim each span carries is exactly "this region changed", never "this is what the
 * rule matched".
 *
 * <h2>Exact, or absent</h2>
 * Regions come from a minimal-edit alignment (LCS over the prefix/suffix-trimmed middle). When
 * the trimmed middle exceeds {@link #MAX_MIDDLE} the answer is {@code null}: the wire omits
 * spans and the panel renders plain text. A truncated or approximated highlight would mark
 * unchanged characters — a lying control in miniature — so the honest degradation is absence.
 * Pure deletions (before-text removed, nothing inserted) mark nothing: there is no after-text
 * character to highlight, and a zero-width marker would claim a position means more than it does.
 */
public final class TransformDiff {

    /** Largest trimmed middle (each side, in chars) the LCS table will take on; beyond → null. */
    static final int MAX_MIDDLE = 1200;

    /** A changed region of the after-text: {@code start} inclusive, {@code end} exclusive. */
    public record Span(int start, int end) { }

    private TransformDiff() { }

    /**
     * @return the changed regions of {@code after} (possibly empty when the texts are equal),
     *         or {@code null} when the diff exceeds the budget and no honest answer fits.
     */
    public static List<Span> changedRegions(String before, String after) {
        int n = before.length();
        int m = after.length();

        // Trim the common prefix and suffix — cheap, and it shrinks the LCS to the changed middle.
        int prefix = 0;
        while (prefix < n && prefix < m && before.charAt(prefix) == after.charAt(prefix)) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < n - prefix && suffix < m - prefix
                && before.charAt(n - 1 - suffix) == after.charAt(m - 1 - suffix)) {
            suffix++;
        }
        int midN = n - prefix - suffix;
        int midM = m - prefix - suffix;
        if (midN == 0 && midM == 0) {
            return List.of();   // equal texts: nothing changed (cannot happen for a real mutator)
        }
        if (midN > MAX_MIDDLE || midM > MAX_MIDDLE) {
            return null;        // over budget: absence, never an approximate highlight
        }
        if (midN == 0) {
            return List.of(new Span(prefix, prefix + midM));   // pure insertion
        }
        if (midM == 0) {
            return List.of();   // pure deletion: no after-text character to mark
        }

        // LCS lengths over the middle, then a traceback marking after-side chars not matched.
        int[][] lcs = new int[midN + 1][midM + 1];
        for (int i = 1; i <= midN; i++) {
            char ci = before.charAt(prefix + i - 1);
            for (int j = 1; j <= midM; j++) {
                lcs[i][j] = ci == after.charAt(prefix + j - 1)
                        ? lcs[i - 1][j - 1] + 1
                        : Math.max(lcs[i - 1][j], lcs[i][j - 1]);
            }
        }
        boolean[] changed = new boolean[midM];
        int i = midN;
        int j = midM;
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0 && before.charAt(prefix + i - 1) == after.charAt(prefix + j - 1)
                    && lcs[i][j] == lcs[i - 1][j - 1] + 1) {
                i--; j--;                       // matched: this after-char is unchanged
            } else if (j > 0 && (i == 0 || lcs[i][j - 1] >= lcs[i - 1][j])) {
                changed[--j] = true;            // inserted/replaced in after
            } else {
                i--;                            // deleted from before: nothing to mark
            }
        }

        List<Span> spans = new ArrayList<>();
        int start = -1;
        for (int k = 0; k <= midM; k++) {
            boolean on = k < midM && changed[k];
            if (on && start < 0) {
                start = k;
            } else if (!on && start >= 0) {
                spans.add(new Span(prefix + start, prefix + k));
                start = -1;
            }
        }
        return List.copyOf(spans);
    }
}
