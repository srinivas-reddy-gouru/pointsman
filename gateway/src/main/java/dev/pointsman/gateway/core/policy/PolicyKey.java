package dev.pointsman.gateway.core.policy;

import java.util.Locale;

/**
 * The CLOSED policy vocabulary: every key a {@code policy_value} row may carry, each naming its
 * composition operator. One key ships in Arc B, because one thing needs it - the allow-list -
 * and everything else waits until something needs it. The design Part 6 vocabulary
 * (MIN_POSITIVE, MAX, UNION, STRONGEST, OR_TRUE, PLATFORM_ONLY, UNDECIDED) is the destination;
 * a new key here is a new constant and its operator, never a migration.
 *
 * <p>Closed the same way {@link dev.pointsman.gateway.core.limit.LimitAttribute} is closed: an
 * unknown key is refused at the write door and rejected at load ({@link #fromWire}), because a
 * stored key nothing will ever read is a control that looks set and does nothing - the
 * lying-controls class.
 */
public enum PolicyKey {

    /** The set of model names a subject may use. Composes by intersection: a lower level can
     *  only narrow, never widen - the same law {@code EffectiveAllowSetCalculator} applies to
     *  the four fixed levels today. */
    ALLOWED_MODELS(Operator.INTERSECT);

    /** The one operator this arc ships. The rest of the Part 6 vocabulary arrives with the
     *  first key that needs it. */
    public enum Operator { INTERSECT }

    private final Operator operator;

    PolicyKey(Operator operator) {
        this.operator = operator;
    }

    public Operator operator() {
        return operator;
    }

    /** The stored spelling: lowercase ({@code allowed_models}). */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Parse the stored spelling, rejecting anything outside the vocabulary LOUDLY. */
    public static PolicyKey fromWire(String wire) {
        for (PolicyKey k : values()) {
            if (k.wireName().equals(wire)) {
                return k;
            }
        }
        throw new IllegalArgumentException(
                "'" + wire + "' is not in the policy key vocabulary (known: allowed_models)");
    }
}
