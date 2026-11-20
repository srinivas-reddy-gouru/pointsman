package dev.pointsman.gateway.core.policy;

import java.util.Locale;

/**
 * WHO a policy value applies to, as ruled in docs/project/design/platform/identity-ruling.md - so this is
 * execution, not decision:
 *
 * <ul>
 *   <li>{@link #SCOPE} carries no id: the value applies to everyone at the scope (and below,
 *       through composition).</li>
 *   <li>{@link #PRINCIPAL} means the subject id is {@code principals.id} - the SAME id space
 *       grants use, which is the whole point of the ruling.</li>
 *   <li>{@link #CREDENTIAL} means the subject id is {@code api_keys.id}.</li>
 * </ul>
 *
 * <p>The id column carries no foreign key (one column, two referents), which is exactly how a
 * third writer could re-split the id space unnoticed - the write door validates the referenced
 * row exists, and the one-id-space pin walks stored ids against both tables in the estate.
 */
public enum PolicySubject {
    SCOPE, PRINCIPAL, CREDENTIAL;

    /** The stored spelling (uppercase, matching the V38 CHECK constraint). */
    public String wireName() {
        return name();
    }

    /** Parse the stored/wire spelling, rejecting anything outside the vocabulary LOUDLY. */
    public static PolicySubject fromWire(String wire) {
        try {
            return valueOf(wire == null ? "" : wire.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "'" + wire + "' is not a policy subject kind (SCOPE, PRINCIPAL, CREDENTIAL)");
        }
    }
}
