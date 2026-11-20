package dev.pointsman.gateway.quality.routing;

import java.util.Optional;
import java.util.UUID;

/**
 * Independent TRUSTED label counts for the optional quality-only exploration inside the qualified set, held in
 * memory and refreshed in the background. Never read from the database on the request path. Empty = unknown, in
 * which case exploration does not run (cost-first decides) - an unknown count is never treated as zero evidence.
 */
public interface QualityLabelCounts {

    /** Successes and failures from unique, finalized trusted labels. */
    record Counts(long successes, long failures) {
    }

    /**
     * What a request's exploration asks for (audit A7, 17 Oct 2026): counts bound to the QUALIFICATION it is served
     * under, not to a model name. {@code servingKey} is the request's own serving key for this candidate - organization,
     * profile and its digest (which binds the qualification epochs, evidence expiry and rubric), model, model version,
     * registry row and pipeline - exactly the key a label for this serving would have been recorded under.
     * {@code policyVersion} is the request's pinned policy.
     */
    record Context(long policyVersion, UUID orgId, String profileId, String model, String servingKey) {
    }

    /**
     * Trusted counts for exactly this serving context, or EMPTY when they are unavailable: none published yet, a
     * truncated or failed refresh, or counts published for another policy version than the request's (a swap during
     * refresh, a stale snapshot). Empty turns exploration off; it is never read as zero failures. A context the
     * current publication covers but no label has reached yet is honestly (0, 0).
     */
    Optional<Counts> trusted(Context context);

    QualityLabelCounts NONE = context -> Optional.empty();
}
