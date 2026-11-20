package dev.pointsman.gateway.guardrail.detect;

import java.util.Optional;
import java.util.Set;

/**
 * GR-5 — the PII engine seam BEHIND the existing rules (never a new rule: operators keep exactly
 * {@code pii} and {@code response-pii} — same names, same params, same disclosure producer, same
 * ordering — and a second PII rule to misconfigure is exactly what they should not get). Selected
 * by {@code pointsman.guardrails.pii.engine: regex|presidio}, default {@code regex} (Ruling G-C: an
 * unconfigured deployment is byte-identical, and the estate proves it).
 *
 * <p>The interface sits at the redact/detect level, DELIBERATELY not at span level (the Phase-0
 * cut-line): {@link RegexEngine} must be byte-identical to the pre-GR-5 path, and that path
 * replaces sequentially per pattern — a collect-spans-then-replace rewrite could subtly differ.
 * Span mechanics are {@link PresidioEngine}'s internal concern, pinned by its overlap fixture.
 */
public interface PiiEngine {

    /** Redact every configured-type entity in {@code text}; count = entities replaced (Ruling G-B). */
    PiiPatterns.RedactionResult redact(String text, Set<PiiPatterns.Type> types);

    /** The first configured-type entity found (block mode), or empty. */
    Optional<PiiPatterns.Type> detect(String text, Set<PiiPatterns.Type> types);
}
