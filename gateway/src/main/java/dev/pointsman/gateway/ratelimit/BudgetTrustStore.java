package dev.pointsman.gateway.ratelimit;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The durable half of the budget fence (budget recovery design 4.1 and its "Phase 1 correction: epoch activation
 * protocol"): which generation of a hash tag's cost counters is trusted, whether its Redis epoch is durably ACTIVE, and
 * what a counter not yet in that generation's set starts from.
 *
 * <p>The limits engine asks {@link #trusted} before every fenced reservation. The Redis half (epoch, counter set,
 * activation flag) is checked inside the scripts. Activation itself runs only through {@link BudgetEpochActivator},
 * which uses {@link #claimActivation} and {@link #acknowledgeActivation}.
 */
public interface BudgetTrustStore {

    /** A trusted generation whose activation is durably ACTIVE, cached per instance; empty otherwise. */
    Optional<Trust> trusted(String tag);

    /**
     * The tag's current durable state, read fresh (never from a cache). A tag that has never had a trust row is created
     * here as generation 1, TRUSTED, activation NONE: under the fence no cost counter can exist for it, and the one-time
     * installation adopted every counter present before the fence.
     */
    State read(String tag);

    /**
     * Step A1: claim activation of {@code generation}. Succeeds from NONE, or from an ACTIVATING claim older than
     * {@code leaseMillis} (a takeover - the epoch that claim may have written admitted nothing). Returns the new claim
     * - its activation id and its fencing token {@code seq}, which increases with every claim of the tag under the same
     * compare-and-set - or empty when another claim holds it or the generation is not the trusted one.
     */
    Optional<Claim> claimActivation(String tag, long generation, long leaseMillis);

    /** One activation claim: its id, and its fencing token (strictly greater than every earlier claim's). */
    record Claim(UUID id, long seq) { }

    /** Step A3: ACTIVATING becomes ACTIVE, only if {@code activationId} still owns the claim. */
    boolean acknowledgeActivation(String tag, long generation, UUID activationId);

    /** Record a durable fence (state FENCED) for {@code generation} and drop cached trust. */
    void fence(String tag, long generation, FenceReason reason);

    /** Forget anything cached for {@code tag}: a fence, a generation change, or an attestation changed its trust. */
    void invalidate(String tag);

    /** The durable state of one tag. {@code activationId} is null for NONE and for a legacy phase-1 ACTIVE row. */
    record State(long generation, String trustState, Activation activation, UUID activationId,
                 long activationStartedAtMillis) {

        public boolean trusted() {
            return "TRUSTED".equals(trustState);
        }
    }

    enum Activation { NONE, ACTIVATING, ACTIVE }

    /** One trusted, durably active generation. */
    record Trust(long generation, Map<String, Long> initialMicros, long trustedAtMillis) {

        /**
         * The init value for a counter not yet in this generation's set, given when its calendar bucket began. An
         * explicit balance (attested or recovered) wins. Otherwise a bucket that began at or after this generation
         * became trusted cannot hold spend from before it, so it starts at zero - only where the counter does not
         * exist ({@code z}). An earlier bucket with no explicit balance has no proof ({@code -}) and fences.
         * Generation 1 is the installation's: every counter present then was adopted, so any absent one is new.
         */
        public String initFor(String counterKey, long bucketStartMillis) {
            Long micros = initialMicros.get(counterKey);
            if (micros != null && generation > 1) {
                return Long.toString(micros);
            }
            if (generation == 1 || bucketStartMillis >= trustedAtMillis) {
                return "z";
            }
            return "-";
        }
    }

    /** The script's fence reasons, in the script's numbering. */
    enum FenceReason {
        EPOCH_MISSING(1), RUN_ID(2), GENERATION(3), COUNTER_LOST(4), SEQ(5), UNINITIALIZED(6), ACTIVATING(7),
        /** Slice S4a: an owed adjustment could not be applied and was PRESERVED (too late, its counter unknown to the
         *  fence, an impossible result, or attempts exhausted): the tag's balance is not provably complete. */
        RECONCILE_PRESERVED(8),
        /** Step 3, B2: an operator fenced a trusted tag through the audited API (its counter is known to be wrong). */
        OPERATOR(100),
        /** Step 3, B2: a declared restore fenced every tag that was TRUSTED in the restored database. */
        DECLARED_RESTORE(101),
        UNTRUSTED(0);

        private final int code;

        FenceReason(int code) {
            this.code = code;
        }

        public static FenceReason of(long code) {
            for (FenceReason r : values()) {
                if (r.code == code) {
                    return r;
                }
            }
            return UNTRUSTED;
        }

        /** Whether this result may be transient (resolved by activation, a rerun or a reload) rather than a loss. */
        public boolean mayBeTransient() {
            return this == EPOCH_MISSING || this == ACTIVATING || this == GENERATION;
        }

        public String wire() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }
}
