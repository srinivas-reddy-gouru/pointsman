package dev.pointsman.gateway.core.policy;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * One policy value: WHERE it attaches (a tree scope), WHO it applies to (the ruled subject
 * dimension), WHICH policy ({@link PolicyKey}, closed vocabulary), and the value itself - for
 * {@code allowed_models}, a set of model names.
 *
 * <p><b>NOTHING READS THIS YET.</b> The four-level {@code EffectiveAllowSetCalculator} keeps
 * deciding what serves; Arc D moves the data plane onto the tree behind its own shadow. This
 * record is storage plus the write door plus the preview, and that is the whole scope.
 *
 * <p><b>Invalid values cannot exist</b> - the {@code ScopePath} discipline: every constraint
 * enforced at construction.
 *
 * <ul>
 *   <li>A {@link PolicySubject#SCOPE} row carries no subject id; any other kind requires one
 *       (mirroring the V38 CHECK, so the domain and the schema refuse the same shapes).</li>
 *   <li>The value set is NON-EMPTY with no blank entries. An empty intersection operand means
 *       deny-all, and deny-all-by-empty-list is deliberately unrepresentable - the same rule
 *       the four-level allow-list enforces today ({@code allowlist_empty_invalid}): absence of
 *       a row is "no opinion", never "deny everything".</li>
 *   <li>The stored spelling is SORTED - one set, one spelling, the V30 idiom - which the
 *       storage layer enforces at serialization; the domain set is order-free.</li>
 * </ul>
 */
public record PolicyValue(UUID id,
                          UUID scopeId,
                          PolicySubject subjectKind,
                          UUID subjectId,
                          PolicyKey key,
                          Set<String> value) {

    public PolicyValue {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(scopeId, "a policy value must attach to a scope");
        Objects.requireNonNull(subjectKind, "a policy value must say who it applies to");
        Objects.requireNonNull(key, "a policy value must name its key");
        Objects.requireNonNull(value, "a policy value must carry a value");

        if (subjectKind == PolicySubject.SCOPE && subjectId != null) {
            throw new IllegalArgumentException(
                    "a SCOPE policy names nobody - subject_id must be absent");
        }
        if (subjectKind != PolicySubject.SCOPE && subjectId == null) {
            throw new IllegalArgumentException("a " + subjectKind.wireName()
                    + " policy must name its subject - subject_id is required");
        }
        if (value.isEmpty()) {
            throw new IllegalArgumentException("a policy value must be non-empty: an empty "
                    + "set under INTERSECT means deny-all, and deny-all-by-empty-list is "
                    + "deliberately unrepresentable - absence of a row is the way to say "
                    + "'no opinion'");
        }
        for (String entry : value) {
            if (entry == null || entry.isBlank()) {
                throw new IllegalArgumentException(
                        "a policy value may not contain blank entries");
            }
        }
        value = Set.copyOf(value);
    }
}
