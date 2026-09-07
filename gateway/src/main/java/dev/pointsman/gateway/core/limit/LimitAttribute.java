package dev.pointsman.gateway.core.limit;

import java.util.Locale;

/**
 * The CLOSED attribute vocabulary a limit rule may name - in {@code applies_when} (which traffic
 * the rule applies to, equality only) and in {@code count_by} (which attributes partition the
 * counter). Closed and fixed by ruling: EQUALITY MATCHING ONLY, no expression language. If
 * something later needs a condition equality cannot express, that is a decision to take then,
 * not machinery to build now.
 *
 * <p>Using the enum as the map key / list element makes an out-of-vocabulary attribute
 * UNREPRESENTABLE in the domain; the store's parse ({@link #fromWire}) is where a hand-edited
 * row's unknown attribute is rejected at load.
 *
 * <p>{@code ENDPOINT} is the one attribute whose VALUE set is closed as well: the endpoints the
 * gateway serves ({@link RequestEndpoint}), declared by each controller at admission and refused
 * at the rules door when a rule names one that is not served.
 */
public enum LimitAttribute {
    SCOPE, PRINCIPAL, CREDENTIAL, SESSION, AGENT, TASK,
    MODEL, PROVIDER, ENDPOINT, ENVIRONMENT, REQUEST_FINGERPRINT;

    /** The stored spelling: lowercase, as the vocabulary was ruled ({@code request_fingerprint}). */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Parse the stored spelling, rejecting anything outside the vocabulary LOUDLY. */
    public static LimitAttribute fromWire(String wire) {
        for (LimitAttribute a : values()) {
            if (a.wireName().equals(wire)) {
                return a;
            }
        }
        throw new IllegalArgumentException(
                "'" + wire + "' is not in the limit attribute vocabulary");
    }
}
