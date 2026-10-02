package dev.pointsman.gateway.quality.routing;

import java.util.Optional;
import java.util.UUID;

/**
 * Independent TRUSTED label counts for the optional quality-only exploration inside the qualified set, held in
 * memory and refreshed in the background. Never read from the database on the request path. Empty = unknown, in
 * which case exploration does not run (cost-first decides) - an unknown count is never treated as zero evidence.
 */
public interface QualityLabelCounts {

    /** Successes and failures from unique, finalized trusted labels for (organization, profile, model). */
    record Counts(long successes, long failures) {
    }

    Optional<Counts> trusted(UUID orgId, String profileId, String model);

    QualityLabelCounts NONE = (org, profile, model) -> Optional.empty();
}
