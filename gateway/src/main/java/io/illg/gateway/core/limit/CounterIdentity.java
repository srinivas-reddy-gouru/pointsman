package io.illg.gateway.core.limit;

import java.util.Map;
import java.util.Objects;

/**
 * A counter's identity, AS RULED: the amount, the window, the applies_when pairs, the count_by
 * attribute names, and the RESOLVED VALUES of those attributes ({@code countByResolved} carries
 * names and values together). Two rules resolving to identical identity COMPOSE, tightest wins;
 * everything else STACKS.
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
                              Map<LimitAttribute, String> countByResolved) {

    public CounterIdentity {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(window, "window");
        appliesWhen = Map.copyOf(appliesWhen == null ? Map.of() : appliesWhen);
        countByResolved = Map.copyOf(countByResolved == null ? Map.of() : countByResolved);
    }
}
