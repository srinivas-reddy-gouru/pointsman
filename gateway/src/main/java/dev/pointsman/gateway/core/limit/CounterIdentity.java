package dev.pointsman.gateway.core.limit;

import java.util.Map;
import java.util.Objects;

/**
 * A counter's identity, AS RULED: the amount, the window, the applies_when pairs, the count_by
 * attribute names, the RESOLVED VALUES of those attributes ({@code countByResolved} carries
 * names and values together) - and, since the engine reads actions, the ACTION. Two rules
 * resolving to identical identity COMPOSE, tightest wins; everything else STACKS.
 *
 * <p><b>Why the action is part of the identity.</b> A warn rule and a block rule over the same
 * traffic mean different things - one is an alarm, one is a wall - and the field's soft-tier
 * pattern sets the warn at a LOWER number than the block. Were the action outside the identity,
 * those two rules would compose and tightest-wins would keep the warn and discard the block: the
 * only rule that refuses would never fire, a stored control silently unenforced. With the action
 * inside, they are two counters, both counting the same stream, each honouring its own number.
 *
 * <p>Follow it through and it behaves correctly in both directions: two scopes' shared budgets
 * both count by scope but resolve DIFFERENT scope values - two counters, both checked (a company
 * budget aggregates across its teams; a team budget is the team's own). Two scopes' per-person
 * rules resolve the SAME person - one counter, the tighter budget (a child tightens, never
 * loosens).
 *
 * <p><b>Changing a window starts a fresh counter.</b> The window is part of this identity, so
 * switching a budget from monthly to weekly abandons the month's accumulated spend and starts
 * from zero. That follows from the identity rule and is not wrong, but it is surprising, and
 * nobody in the field documents it - hence this note, where the identity is computed.
 */
public record CounterIdentity(LimitAmount amount,
                              LimitWindow window,
                              Map<LimitAttribute, String> appliesWhen,
                              Map<LimitAttribute, String> countByResolved,
                              LimitAction action) {

    public CounterIdentity {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(window, "window");
        Objects.requireNonNull(action, "action");
        appliesWhen = Map.copyOf(appliesWhen == null ? Map.of() : appliesWhen);
        countByResolved = Map.copyOf(countByResolved == null ? Map.of() : countByResolved);
    }
}
