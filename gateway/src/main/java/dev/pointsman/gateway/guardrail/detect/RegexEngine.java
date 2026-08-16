package dev.pointsman.gateway.guardrail.detect;

import java.util.Optional;
import java.util.Set;

/**
 * GR-5 — the default engine: today's {@link PiiPatterns}, delegated VERBATIM. Byte-identical by
 * construction — this class deliberately contains no logic at all, so the regex path cannot drift
 * from its pre-seam behavior (the review bar for the extraction).
 */
public final class RegexEngine implements PiiEngine {

    @Override
    public PiiPatterns.RedactionResult redact(String text, Set<PiiPatterns.Type> types) {
        return PiiPatterns.redact(text, types);
    }

    @Override
    public Optional<PiiPatterns.Type> detect(String text, Set<PiiPatterns.Type> types) {
        return PiiPatterns.detect(text, types);
    }
}
