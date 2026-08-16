package dev.pointsman.gateway.core.limit;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One limit rule (design.md Part 8, as the shape has since been ruled): what it applies to,
 * what it counts, how much is allowed over what window, and what happens at the ceiling.
 *
 * <p><b>NOTHING READS THIS YET.</b> No resolution, no composition, no counters, no enforcement -
 * the shape exists and can be stored, and that is all. Composition down the scope path happens
 * later, at {@code scope_id}.
 *
 * <p><b>Invalid rules cannot exist</b> - the {@code ScopePath} discipline: every constraint is
 * enforced at construction, so a malformed rule is rejected where it is made rather than caught
 * wherever it is first used. The attribute vocabulary is closed at the type level
 * ({@link LimitAttribute}); equality matching only, by ruling - no expression language.
 *
 * @param id              storage identity
 * @param scopeId         where the rule attaches; applies here and below (composition later)
 * @param appliesWhen     attribute-equals-value pairs, ALL of which must hold for the rule to
 *                        apply; empty = applies to all traffic at the scope
 * @param countBy         attributes that partition the counter (one counter per distinct value
 *                        combination); empty = one shared counter at the scope
 * @param amount          what is counted
 * @param budget          the ceiling; positive, at most 6 decimal places (the stored precision -
 *                        accepting more would round silently, and a budget that stores as a
 *                        different number than was configured is a lie with decimals)
 * @param window          over what period
 * @param action          what happens at the ceiling (stored by name only in this commit)
 * @param actionAppliesTo what the action affects, from the same closed vocabulary
 * @param actionDuration  how long the action persists once tripped; only meaningful on actions
 *                        that CAN persist ({@link LimitAction#canPersist()}), optional
 * @param degradeTo       the model over-the-number traffic falls to - REQUIRED for DEGRADE,
 *                        REFUSED for every other action (the action-duration discipline). The
 *                        rule names its own target: deriving it from the registry's
 *                        error-fallback ladder would be a policy nobody wrote, and the two
 *                        ladders answer different owners' questions
 */
public record LimitRule(UUID id,
                        UUID scopeId,
                        Map<LimitAttribute, String> appliesWhen,
                        List<LimitAttribute> countBy,
                        LimitAmount amount,
                        BigDecimal budget,
                        LimitWindow window,
                        LimitAction action,
                        LimitAttribute actionAppliesTo,
                        Duration actionDuration,
                        String degradeTo) {

    /** The stored numeric is NUMERIC(20,6): 6 decimal places, 14 integer digits. */
    private static final int BUDGET_SCALE = 6;
    private static final int BUDGET_INTEGER_DIGITS = 14;

    /**
     * WRITE-TIME SHAPE EQUALITY: same amount, window, applies_when, count_by and action. At ONE
     * scope, two such rules resolve identical counter identity for every request - they would
     * COMPOSE, tightest winning, and a reader would see one number in one place, another
     * elsewhere, and enforcement at the tighter of two things they did not know were two. The
     * door refuses the second as a conflict. Budget is deliberately NOT part of the shape: a
     * same-shape create with a different number is an edit trying to be a row.
     */
    public boolean sameCounterShape(LimitRule other) {
        return amount == other.amount()
                && window.equals(other.window())
                && appliesWhen.equals(other.appliesWhen())
                && countBy.equals(other.countBy())
                && action == other.action();
    }

    /**
     * ACROSS scopes: shape-equal rules compose for EVERY request - their identities resolve the
     * same wherever the request came from - UNLESS they count by scope. An empty count_by
     * normalizes to [scope], and a scope-counted rule resolves ITS OWN scope, so such rules
     * STACK across scopes: a company total and a team total are different constraints, both
     * checked, and no honesty clamp compares them.
     */
    public boolean composesAcrossScopes(LimitRule other) {
        return sameCounterShape(other)
                && !countBy.isEmpty() && !countBy.contains(LimitAttribute.SCOPE);
    }

    /** The pre-degrade shape: every existing rule kind, no target. Zero call-site churn - a
     *  DEGRADE rule built through here refuses in the canonical constructor (no target). */
    public LimitRule(UUID id, UUID scopeId, Map<LimitAttribute, String> appliesWhen,
                     List<LimitAttribute> countBy, LimitAmount amount, BigDecimal budget,
                     LimitWindow window, LimitAction action, LimitAttribute actionAppliesTo,
                     Duration actionDuration) {
        this(id, scopeId, appliesWhen, countBy, amount, budget, window, action, actionAppliesTo,
                actionDuration, null);
    }

    public LimitRule {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(scopeId, "a rule must attach to a scope");
        Objects.requireNonNull(amount, "a rule must say what it counts");
        Objects.requireNonNull(budget, "a rule must have a budget");
        Objects.requireNonNull(window, "a rule must have a window");
        Objects.requireNonNull(action, "a rule must name an action");
        Objects.requireNonNull(actionAppliesTo, "a rule must say what its action affects");

        appliesWhen = appliesWhen == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(appliesWhen));
        for (Map.Entry<LimitAttribute, String> e : appliesWhen.entrySet()) {
            if (e.getValue() == null || e.getValue().isBlank()) {
                throw new IllegalArgumentException("applies_when." + e.getKey().wireName()
                        + " must equal a non-blank value - a blank equality matches nothing "
                        + "and stores as a rule that can never apply");
            }
        }

        countBy = countBy == null ? List.of() : List.copyOf(countBy);
        if (countBy.stream().distinct().count() != countBy.size()) {
            throw new IllegalArgumentException("count_by lists an attribute twice - a duplicate "
                    + "partition dimension is meaningless and would key counters misleadingly: "
                    + countBy);
        }

        if (budget.signum() <= 0) {
            throw new IllegalArgumentException("a budget must be positive, got " + budget);
        }
        if (budget.stripTrailingZeros().scale() > BUDGET_SCALE) {
            throw new IllegalArgumentException("a budget carries at most " + BUDGET_SCALE
                    + " decimal places (the stored precision) - " + budget
                    + " would be silently rounded, and a budget that stores as a different "
                    + "number than was configured is a lie with decimals");
        }
        if (budget.precision() - budget.scale() > BUDGET_INTEGER_DIGITS) {
            throw new IllegalArgumentException("a budget holds at most " + BUDGET_INTEGER_DIGITS
                    + " integer digits (the stored precision), got " + budget);
        }
        // Canonical scale 6 = the stored scale, fixed at construction so a rule ALWAYS equals its
        // own reload (NUMERIC(20,6) comes back at scale 6, and BigDecimal.equals is scale-aware).
        // Widening only - a scale above 6 was rejected above, so no rounding can occur here.
        budget = budget.setScale(BUDGET_SCALE);

        if (actionDuration != null) {
            if (!action.canPersist()) {
                throw new IllegalArgumentException("action " + action + " cannot persist once "
                        + "tripped, so a duration on it would be stored and never honoured");
            }
            if (actionDuration.isZero() || actionDuration.isNegative()) {
                throw new IllegalArgumentException(
                        "an action duration must be positive, got " + actionDuration);
            }
        }
        // A BUDGET METERS A CALENDAR PERIOD. Cost counters join calendar windows only, so a
        // rolling cost window would be stored and never tracked - a control accepting a value
        // it does not honour. Refused for EVERY action (this generalizes what was a
        // throttle-specific guard: the reason was never about throttle).
        if (amount == LimitAmount.COST && window.kind() != LimitWindow.Kind.CALENDAR) {
            throw new IllegalArgumentException("a cost rule requires a CALENDAR window: a "
                    + "budget meters a calendar period, and a rolling cost window would be "
                    + "stored and never tracked");
        }
        // And THROTTLE's wait is DERIVED from the counter's refill, which a calendar budget
        // does not have until its period boundary - the derived delay would be the rest of the
        // period, a block wearing a throttle's name. (Every cost window is calendar by the
        // guard above, so this refuses throttle on cost entirely.)
        if (action == LimitAction.THROTTLE && amount == LimitAmount.COST) {
            throw new IllegalArgumentException("a THROTTLE on a calendar cost rule is refused: "
                    + "a budget has no refill until its period boundary, so no honest delay can "
                    + "be derived - use BLOCK (or WARN)");
        }
        // The degrade target: required for DEGRADE (a degrade with nowhere to fall is not a
        // rule), refused elsewhere (a target nothing reads would be stored and never honoured),
        // and never the model the rule itself governs (falling to yourself is a config error).
        if (action == LimitAction.DEGRADE) {
            if (degradeTo == null || degradeTo.isBlank()) {
                throw new IllegalArgumentException(
                        "a DEGRADE rule requires degrade_to - the model its traffic falls to");
            }
            if (degradeTo.equals(appliesWhen.get(LimitAttribute.MODEL))) {
                throw new IllegalArgumentException("a DEGRADE rule may not name the model it "
                        + "governs as its own target (" + degradeTo + ")");
            }
        } else if (degradeTo != null) {
            throw new IllegalArgumentException("degrade_to is only meaningful on DEGRADE - on "
                    + action + " it would be stored and never honoured");
        }
        // A halt persists against a CALLER-CHOSEN identifier, so its lifetime must be said:
        // an unbounded halt keyed to a cooperative value is a footgun with no owner.
        if (action == LimitAction.HALT_SESSION && actionDuration == null) {
            throw new IllegalArgumentException("a HALT_SESSION rule requires an action_duration "
                    + "- how long the halt persists; an unbounded halt keyed to a caller-chosen "
                    + "identifier has no owner");
        }
    }
}
