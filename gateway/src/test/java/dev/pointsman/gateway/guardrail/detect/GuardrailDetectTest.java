package dev.pointsman.gateway.guardrail.detect;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link Luhn}, {@link PiiPatterns}, and the {@link BoundedCharSequence} ReDoS guard. */
class GuardrailDetectTest {

    // ── Luhn ───────────────────────────────────────────────────────────────────────

    @Test
    void luhnValidatesRealCardsAndRejectsRandomDigits() {
        assertThat(Luhn.isValid("4111111111111111")).isTrue();   // Visa test number
        assertThat(Luhn.isValid("4111 1111 1111 1111")).isTrue(); // separators ignored
        assertThat(Luhn.isValid("1111111111111111")).isFalse();
        assertThat(Luhn.isValid("123")).isFalse();                // too short
    }

    // ── PiiPatterns ────────────────────────────────────────────────────────────────

    @Test
    void redactsStructuredPiiWithPlaceholders() {
        var r = PiiPatterns.redact("email me at jane.doe@example.com or call (555) 123-4567",
                Set.of(PiiPatterns.Type.EMAIL, PiiPatterns.Type.PHONE));
        assertThat(r.changed()).isTrue();
        assertThat(r.text()).contains("[REDACTED_EMAIL]").contains("[REDACTED_PHONE]");
        assertThat(r.text()).doesNotContain("jane.doe@example.com");
    }

    @Test
    void creditCardOnlyRedactedWhenLuhnValid() {
        var valid = PiiPatterns.redact("card 4111 1111 1111 1111", Set.of(PiiPatterns.Type.CREDIT_CARD));
        assertThat(valid.text()).contains("[REDACTED_CREDIT_CARD]");

        var invalid = PiiPatterns.redact("ref 1234 5678 9012 3456", Set.of(PiiPatterns.Type.CREDIT_CARD));
        assertThat(invalid.changed()).isFalse(); // fails Luhn → left alone (no false positive)
    }

    @Test
    void detectReturnsTypeAndCleanTextIsUnchanged() {
        assertThat(PiiPatterns.detect("ssn 123-45-6789", Set.of(PiiPatterns.Type.SSN)))
                .contains(PiiPatterns.Type.SSN);
        var clean = PiiPatterns.redact("What is the capital of France?", PiiPatterns.DEFAULT_TYPES);
        assertThat(clean.changed()).isFalse();
        assertThat(clean.text()).isEqualTo("What is the capital of France?");
    }

    @Test
    void doesNotFalsePositiveOnEverydayNumbersOrPartialEmails() {
        // plain numbers / decimals are not SSN/phone/card
        assertThat(PiiPatterns.redact("the answer is 42 and pi is 3.14159 over 1000 runs",
                PiiPatterns.DEFAULT_TYPES).changed()).isFalse();
        // an address with no dotted TLD is not an email
        assertThat(PiiPatterns.detect("ping user@localhost for help", Set.of(PiiPatterns.Type.EMAIL))).isEmpty();
        // null/empty are safe
        assertThat(PiiPatterns.redact(null, PiiPatterns.DEFAULT_TYPES).changed()).isFalse();
        assertThat(PiiPatterns.redact("", PiiPatterns.DEFAULT_TYPES).changed()).isFalse();
    }

    // ── BoundedCharSequence (ReDoS guard) ──────────────────────────────────────────

    @Test
    void boundedCharSequenceAbortsAfterBudget() {
        BoundedCharSequence seq = new BoundedCharSequence("abcdef", 3);
        assertThatThrownBy(() -> { for (int i = 0; i < 6; i++) seq.charAt(i % seq.length()); })
                .isInstanceOf(BoundedCharSequence.ReDoSAbortedException.class);
    }

    @Test
    void boundedSequenceTripsAGenuinelyBacktrackingRegex() {
        // (.*a){25} over a no-'a' run forces heavy backtracking; with a tiny budget the guard aborts
        // it instead of letting the matcher churn (the BlockedPatternRule fails open on this).
        Pattern backtracker = Pattern.compile("(.*a){25}");
        BoundedCharSequence seq = new BoundedCharSequence("x".repeat(200), 50_000L);
        assertThatThrownBy(() -> backtracker.matcher(seq).find())
                .isInstanceOf(BoundedCharSequence.ReDoSAbortedException.class);
    }
}
