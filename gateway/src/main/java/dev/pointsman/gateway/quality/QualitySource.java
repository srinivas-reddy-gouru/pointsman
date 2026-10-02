package dev.pointsman.gateway.quality;

import java.util.Locale;
import java.util.Optional;

/**
 * Where a quality assessment came from. The source decides which NAMESPACE the evidence lands in, and namespaces
 * never mix: only {@link Namespace#TRUSTED} evidence can ever support qualification, a judge's output stays a
 * {@link Namespace#PROXY} until a separate calibration says otherwise, and a voluntary rating is a preference
 * signal for triage, never a quality sample.
 */
public enum QualitySource {
    /** An application validator registered by an administrator for this organization and rubric. */
    TRUSTED_VALIDATOR(Namespace.TRUSTED, 2),
    /** A reviewed gold assessment (human review against the rubric), submitted by a registered validator key. */
    REVIEWED_GOLD(Namespace.TRUSTED, 3),
    /** A model judge. A proxy until calibrated; never counted toward qualification in this release. */
    JUDGE_PROXY(Namespace.PROXY, 1),
    /** A caller's voluntary rating. Self-selected; never a representative sample. */
    VOLUNTARY(Namespace.VOLUNTARY, 0);

    public enum Namespace { TRUSTED, PROXY, VOLUNTARY }

    private final Namespace namespace;
    private final int precedence;

    QualitySource(Namespace namespace, int precedence) {
        this.namespace = namespace;
        this.precedence = precedence;
    }

    public Namespace namespace() {
        return namespace;
    }

    /** Higher wins inside a namespace when sources disagree (gold over validator). */
    public int precedence() {
        return precedence;
    }

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Optional<QualitySource> parse(String wire) {
        if (wire == null) {
            return Optional.empty();
        }
        for (QualitySource s : values()) {
            if (s.wire().equals(wire.trim().toLowerCase(Locale.ROOT))) {
                return Optional.of(s);
            }
        }
        return Optional.empty();
    }
}
