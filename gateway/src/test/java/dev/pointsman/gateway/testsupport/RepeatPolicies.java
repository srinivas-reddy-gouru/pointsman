package dev.pointsman.gateway.testsupport;

import dev.pointsman.gateway.routing.RepeatPolicy;

/**
 * Test-only repeat policies (successor of gb3). Production sends nothing again after a provider's error answer
 * ({@link RepeatPolicy#EVIDENCE_ONLY}; pinned in AmbiguousSendRuleTest and in the rewritten contract tests). Many tests use an
 * error answer only to make the ladder hop, and examine what a hop does - rung order, spans, cache binding, reward and
 * credential attribution, redaction. They install {@link #PERMIT_ALL} so that property stays pinned for the day a repeat is
 * permitted by evidence, and restore production after each test. Test sources only: it never ships.
 */
public final class RepeatPolicies {

    private RepeatPolicies() {
    }

    /** Every observed provider error may be followed by the ladder's next hop (the pre-successor behaviour). */
    public static final RepeatPolicy PERMIT_ALL = (failed, next, failure) -> true;
}
