package dev.pointsman.gateway.ratelimit;

import java.util.Map;
import java.util.Optional;

/**
 * The durable half of the budget fence (budget recovery design 4.1): which generation of a hash tag's cost counters
 * is trusted, and what a counter not yet in that generation's set starts from.
 *
 * <p>The limits engine asks this before every fenced reservation and tells it when a script fenced. The Redis half,
 * the epoch and the counter set, is checked inside the scripts; this never decides admission on its own.
 */
public interface BudgetTrustStore {

    /**
     * The trusted generation for {@code tag}, or empty when the tag is fenced or recovering (refuse). A tag that has
     * never had a trust row is created here as generation 1 with no counters: under the fence no cost counter can
     * exist for it, and the one-time installation adopted every counter present before the fence.
     */
    Optional<Trust> trusted(String tag);

    /**
     * A script reported that {@code tag}'s epoch is not the trusted one. Records the fence durably (state
     * FENCED, reason logged) unless the epoch is merely not yet written for a generation this store just created,
     * in which case it returns true and the caller may install the epoch and re-attempt once.
     */
    boolean fenced(String tag, long generation, FenceReason reason);

    /** The epoch for {@code tag}'s current generation is now written in Redis: from here a missing epoch is a loss. */
    void epochInstalled(String tag, long generation);

    /** Forget anything cached for {@code tag}: an attestation changed its trust, and this instance must see it now. */
    default void invalidate(String tag) {
    }

    /** One trusted generation. */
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

        /**
         * The init value for a counter not yet in this generation's set: generation 1 starts every counter at zero
         * (installation adopted the ones that existed), a later generation only from an explicit row, else none.
         */
        public String initFor(String counterKey) {
            if (generation == 1) {
                return "z";   // zero only where the counter does not exist: an unadopted pre-fence counter fences
            }
            Long micros = initialMicros.get(counterKey);
            return micros == null ? "-" : Long.toString(micros);
        }
    }

    /** The script's fence reasons, in the script's numbering. */
    enum FenceReason {
        EPOCH_MISSING(1), RUN_ID(2), GENERATION(3), COUNTER_LOST(4), SEQ(5), UNINITIALIZED(6), UNTRUSTED(0);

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

        public String wire() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }
}
