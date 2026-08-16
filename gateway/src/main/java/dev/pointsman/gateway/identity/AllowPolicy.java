package dev.pointsman.gateway.identity;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.List;
import java.util.Set;

/**
 * One scope level's allow policy as the bundle carries it — the DOMAIN twin of the stored
 * {@link AllowPolicyKind} + {@code allowed_models} pair. Sealed: a level either restricts to an
 * explicit set or contributes nothing ({@link Inherit} — the intersection identity, the twin of
 * {@code Limits.NONE} for absent parents). REQ-S2-08: this is the ONE inherit sentinel; there is
 * no per-level special.
 *
 * <p>Jackson-polymorphic because the bundle is L2-serialized (Redis) — the {@code kind}
 * discriminator keeps the round-trip stable.
 *
 * <p>An {@link Explicit} with an EMPTY set is invalid input at the admin API (REQ-S2-04) and
 * unreachable via the V11 backfill; if a corrupt row ever produces one anyway, it means
 * "restricts to nothing" — ∅ is ∅, never ∞ (fail-safe in the narrowing direction).
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes({
        @JsonSubTypes.Type(value = AllowPolicy.Explicit.class, name = "explicit"),
        @JsonSubTypes.Type(value = AllowPolicy.Inherit.class, name = "inherit")
})
public sealed interface AllowPolicy permits AllowPolicy.Explicit, AllowPolicy.Inherit {

    /** This level restricts to exactly {@code models}. */
    record Explicit(Set<String> models) implements AllowPolicy {
        public Explicit {
            models = models == null ? Set.of() : Set.copyOf(models);
        }
    }

    /** This level contributes no restriction (absent parent, or an authored INHERIT). */
    record Inherit() implements AllowPolicy {
        public static final Inherit INSTANCE = new Inherit();
    }

    /** The domain policy for a stored (kind, list) pair; a null kind reads as INHERIT. */
    static AllowPolicy of(AllowPolicyKind kind, List<String> models) {
        if (kind != AllowPolicyKind.EXPLICIT) {
            return Inherit.INSTANCE;
        }
        return new Explicit(models == null ? Set.of() : Set.copyOf(models));
    }

    static AllowPolicy inherit() {
        return Inherit.INSTANCE;
    }
}
