package dev.pointsman.gateway.quality;

import java.util.Locale;
import java.util.Optional;

/** A rubric's binary verdict. {@link #UNKNOWN} is recorded and contributes NOTHING: it is not a failure, not a
 *  success and not a sample. */
public enum QualityOutcome {
    SUCCESS, FAILURE, UNKNOWN;

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Optional<QualityOutcome> parse(String wire) {
        if (wire == null) {
            return Optional.empty();
        }
        for (QualityOutcome o : values()) {
            if (o.wire().equals(wire.trim().toLowerCase(Locale.ROOT))) {
                return Optional.of(o);
            }
        }
        return Optional.empty();
    }
}
