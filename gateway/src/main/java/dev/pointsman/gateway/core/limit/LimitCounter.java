package dev.pointsman.gateway.core.limit;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * One counter a request would be checked against: the identity it counts under, the ceiling, and
 * the action the governing rule names. NOTHING ENFORCES THIS - it is the resolver's OUTPUT shape;
 * nothing calls the resolver, nothing counts, nothing refuses.
 *
 * <p>When identical identities compose, the TIGHTER rule wins WHOLESALE (a rule is one decision;
 * splicing one rule's budget with another's would enforce a rule nobody wrote). The action is
 * part of the identity, so composed rules SHARE it by construction - wholesale now governs the
 * duration, the applies-to, and the provenance riding with the tighter budget. On equal budgets
 * the earlier rule on the root-first walk stands - deterministic.
 *
 * @param identity what the counter counts under
 * @param budget   the ceiling (the tightest, where rules composed)
 * @param action   the winning rule's action, BY NAME (the ladder's semantics come later)
 * @param actionAppliesTo what that action affects
 * @param actionDuration  how long it persists once tripped, or null
 * @param ruleId   the winning rule - provenance for the surface that will explain a refusal
 * @param degradeTo the winning DEGRADE rule's named target (null for every other action);
 *                  where identical-identity degrade rules compose, the tighter rule's target
 *                  rides with its budget - wholesale, one rule one decision
 * @param ruleScopeId the winning rule's OWN scope - what decides whether this counter is shared
 *                  across tenants, and therefore which Redis Cluster slot it may live on. It is
 *                  the rule's scope rather than the request's: a rule attached above the tenant
 *                  wall is counted by every tenant's traffic, and a key tagged by the requesting
 *                  tenant would split it into one counter per tenant - a ceiling that silently
 *                  multiplies by tenant count. Rides with the tighter budget on composition,
 *                  exactly like {@code ruleId}, so the tag and the key that carries it always
 *                  come from the same rule.
 */
public record LimitCounter(CounterIdentity identity,
                           BigDecimal budget,
                           LimitAction action,
                           LimitAttribute actionAppliesTo,
                           Duration actionDuration,
                           UUID ruleId,
                           String degradeTo,
                           UUID ruleScopeId) {

    public LimitCounter {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(actionAppliesTo, "actionAppliesTo");
        Objects.requireNonNull(ruleId, "ruleId");
        Objects.requireNonNull(ruleScopeId, "ruleScopeId");
    }
}
