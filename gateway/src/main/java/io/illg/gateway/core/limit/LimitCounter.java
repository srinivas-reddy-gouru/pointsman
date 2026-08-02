package io.illg.gateway.core.limit;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * One counter a request would be checked against: the identity it counts under, the ceiling, and
 * the action the governing rule names. NOTHING ENFORCES THIS - it is the resolver's OUTPUT shape;
 * nothing calls the resolver, nothing counts, nothing refuses.
 *
 * <p>When identical identities compose, the TIGHTER rule wins WHOLESALE - its budget and its
 * action together (a rule is one decision; splicing one rule's budget with another's action would
 * enforce a rule nobody wrote). On equal budgets the earlier rule on the root-first walk stands -
 * deterministic, and the outermost setter of an equal ceiling is the one whose action was set
 * with the widest intent.
 *
 * @param identity what the counter counts under
 * @param budget   the ceiling (the tightest, where rules composed)
 * @param action   the winning rule's action, BY NAME (the ladder's semantics come later)
 * @param actionAppliesTo what that action affects
 * @param actionDuration  how long it persists once tripped, or null
 * @param ruleId   the winning rule - provenance for the surface that will explain a refusal
 */
public record LimitCounter(CounterIdentity identity,
                           BigDecimal budget,
                           LimitAction action,
                           LimitAttribute actionAppliesTo,
                           Duration actionDuration,
                           UUID ruleId) {

    public LimitCounter {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(actionAppliesTo, "actionAppliesTo");
        Objects.requireNonNull(ruleId, "ruleId");
    }
}
