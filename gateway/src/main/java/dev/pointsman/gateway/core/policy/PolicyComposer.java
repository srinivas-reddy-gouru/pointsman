package dev.pointsman.gateway.core.policy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The one composition this arc ships: INTERSECT down the scope path, root first. A pure
 * function of the rows it is handed - no I/O, no clock, no snapshot - which is what lets Arc
 * D's shadow call it beside the four-level calculator and compare composed results rather than
 * booleans.
 *
 * <p>The law is {@code EffectiveAllowSetCalculator}'s, restated over the tree: a level that
 * says nothing contributes nothing (the intersection identity, NEVER an empty set); a level
 * that speaks can only narrow what arrived from above. An all-silent path composes to
 * "unrestricted", represented as an ABSENT value rather than a materialized catalog - the
 * catalog is the registry's to provide, and this composer deliberately does not know it.
 *
 * <p><b>Provenance is per entry, because under INTERSECT there is no single winner.</b> The
 * effective set is what SURVIVED every speaking level, so the honest provenance answers are:
 * which levels spoke ({@link Effective#restricting()}), and for each speaking level, what it
 * removed from the running set ({@link Level#removed()}) - a level with a non-empty
 * {@code removed} is BINDING (it changed the outcome); a speaking level that removed nothing
 * was already inside what arrived from above.
 */
public final class PolicyComposer {

    private PolicyComposer() {
    }

    /** One level of the composition, root first, with what happened there. */
    public record Level(UUID scopeId,
                        PolicyValue row,
                        Set<String> removed) {
        public boolean binding() {
            return !removed.isEmpty();
        }
    }

    /**
     * The composed result. {@code value} is null when NO level spoke - "unrestricted", which
     * is not the same as an empty set (an empty set means the speaking levels conflict until
     * nothing survives, and {@code conflictEmpty} flags it, the {@code intersectionEmpty}
     * distinction the four-level calculator already draws).
     */
    public record Effective(Set<String> value,
                            List<Level> levels,
                            List<UUID> restricting,
                            boolean conflictEmpty) {
        public boolean unrestricted() {
            return value == null;
        }
    }

    /**
     * Composes rows down a path. {@code rowsRootFirst} carries at most one row per scope (the
     * storage uniqueness) and MUST be ordered root to target; a scope with no row for the key
     * simply does not appear. Rows must all carry the same key, and the key's operator must be
     * INTERSECT - handed anything else, this refuses loudly rather than composing wrongly.
     */
    public static Effective intersect(List<PolicyValue> rowsRootFirst) {
        Set<String> running = null;
        List<Level> levels = new ArrayList<>();
        List<UUID> restricting = new ArrayList<>();
        PolicyKey key = null;

        for (PolicyValue row : rowsRootFirst) {
            if (key == null) {
                key = row.key();
                if (key.operator() != PolicyKey.Operator.INTERSECT) {
                    throw new IllegalArgumentException("PolicyComposer.intersect handed key '"
                            + key.wireName() + "' whose operator is " + key.operator());
                }
            } else if (row.key() != key) {
                throw new IllegalArgumentException("one composition, one key: got "
                        + key.wireName() + " and " + row.key().wireName());
            }

            Set<String> removed;
            if (running == null) {
                running = new TreeSet<>(row.value());
                removed = Set.of();
            } else {
                removed = new TreeSet<>(running);
                removed.removeAll(row.value());
                running.retainAll(row.value());
            }
            restricting.add(row.scopeId());
            levels.add(new Level(row.scopeId(), row, Set.copyOf(removed)));
        }

        boolean conflictEmpty = running != null && running.isEmpty();
        return new Effective(running == null ? null : Set.copyOf(new HashSet<>(running)),
                List.copyOf(levels), List.copyOf(restricting), conflictEmpty);
    }
}
