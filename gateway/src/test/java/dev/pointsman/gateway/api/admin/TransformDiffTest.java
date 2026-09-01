package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.api.admin.TransformDiff.Span;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link TransformDiff}: spans are exact changed regions of the after-text, or absent — never
 * approximate. The redaction shapes are the real ones ({@code [REDACTED_*]} replacement,
 * prefix insertion), plus the budget and degenerate cases.
 */
class TransformDiffTest {

    @Test
    @DisplayName("a single redaction spans exactly the inserted marker")
    void singleRedaction() {
        String before = "Please email the report to maria.lopez@example.com today";
        String after = "Please email the report to [REDACTED_EMAIL] today";
        List<Span> spans = TransformDiff.changedRegions(before, after);
        assertThat(spans).hasSize(1);
        Span s = spans.get(0);
        assertThat(after.substring(s.start(), s.end())).contains("REDACTED_EMAIL");
        // nothing outside the span differs from the original's frame
        assertThat(after.substring(0, s.start())).isEqualTo(before.substring(0, s.start()));
        assertThat(after.substring(s.end())).isEqualTo(before.substring(before.length() - (after.length() - s.end())));
    }

    @Test
    @DisplayName("two separated redactions produce two spans - never one enclosing region marking unchanged text")
    void twoRedactions() {
        String before = "mail a@b.com and call 555-867-5309 soon";
        String after = "mail [REDACTED_EMAIL] and call [REDACTED_PHONE] soon";
        List<Span> spans = TransformDiff.changedRegions(before, after);
        assertThat(spans).hasSize(2);
        assertThat(after.substring(spans.get(0).start(), spans.get(0).end())).contains("REDACTED_EMAIL");
        assertThat(after.substring(spans.get(1).start(), spans.get(1).end())).contains("REDACTED_PHONE");
        // the unchanged text between them is NOT inside any span
        int betweenStart = spans.get(0).end();
        int betweenEnd = spans.get(1).start();
        assertThat(after.substring(betweenStart, betweenEnd)).contains(" and call ");
    }

    @Test
    @DisplayName("a pure prefix insertion spans exactly the inserted text")
    void prefixInsertion() {
        String before = "summarize this document";
        String after = "[policy: be terse] summarize this document";
        List<Span> spans = TransformDiff.changedRegions(before, after);
        assertThat(spans).containsExactly(new Span(0, "[policy: be terse] ".length()));
    }

    @Test
    @DisplayName("equal texts: empty; pure deletion: empty (no after-char to mark); over budget: null")
    void degenerateAndBudget() {
        assertThat(TransformDiff.changedRegions("same", "same")).isEmpty();
        assertThat(TransformDiff.changedRegions("keep this not-that", "keep this")).isEmpty();

        String bigBefore = "x".repeat(TransformDiff.MAX_MIDDLE + 100);
        String bigAfter = "y".repeat(TransformDiff.MAX_MIDDLE + 100);
        assertThat(TransformDiff.changedRegions(bigBefore, bigAfter))
                .as("over budget answers null, never an approximate highlight")
                .isNull();
    }

    @Test
    @DisplayName("spans are ordered, non-overlapping, in-bounds - the panel's validation contract")
    void spansWellFormed() {
        String before = "a@b.com one c@d.com two e@f.com";
        String after = "[R] one [R] two [R]";
        List<Span> spans = TransformDiff.changedRegions(before, after);
        assertThat(spans).isNotNull().isNotEmpty();
        int cursor = 0;
        for (Span s : spans) {
            assertThat(s.start()).isGreaterThanOrEqualTo(cursor);
            assertThat(s.end()).isGreaterThan(s.start());
            assertThat(s.end()).isLessThanOrEqualTo(after.length());
            cursor = s.end();
        }
    }
}
