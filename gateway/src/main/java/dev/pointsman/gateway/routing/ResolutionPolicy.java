package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.identity.IdentityBundle;

import java.util.Locale;

/**
 * The effective resolution policy for ONE request: global {@code pointsman.resolution.*} defaults ⊕
 * the key's per-key overrides (nullable bundle fields; null = global) ⊕ the per-request
 * {@code X-Routing-Mode} header (D-S3-2, ruled: the header expresses per-request intent and wins
 * WITHIN E(r) — it cannot escape the set anyway).
 */
public record ResolutionPolicy(UnknownModel unknownModel, OnDenied onDenied, String routingModeHeader) {

    /** {@code pointsman.resolution.unknown-model} — what an unresolvable name becomes (REQ-S3-06). */
    public enum UnknownModel {
        /** Default: UNRESOLVABLE ≡ BLANK — collapse into the blank flow (availability by
         *  removing a special case). */
        FALLBACK_TO_ALLOWED,
        /** Ladder yes, blank-collapse no: unresolvable ⇒ 400 {@code model_unresolvable}. */
        RESOLVE_ONLY,
        /** Only exact ids accepted; anything else ⇒ 400. */
        REJECT;

        public static UnknownModel parse(String value, UnknownModel fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "fallback-to-allowed" -> FALLBACK_TO_ALLOWED;
                case "resolve-only" -> RESOLVE_ONLY;
                case "reject" -> REJECT;
                default -> fallback;
            };
        }
    }

    /** {@code pointsman.resolution.on-denied} — evident-intent-outside-A\* handling (REQ-S3-05). */
    public enum OnDenied {
        /** Default: 403 {@code model_not_allowed} — the permission signal is preserved. */
        REJECT,
        /** Explicit opt-in: DENIED converts to the UNRESOLVABLE flow ({@code substituted}). */
        SUBSTITUTE;

        public static OnDenied parse(String value, OnDenied fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "reject" -> REJECT;
                case "substitute" -> SUBSTITUTE;
                default -> fallback;
            };
        }
    }

    /** Global defaults ⊕ per-key overrides ⊕ per-request header. */
    public static ResolutionPolicy effective(UnknownModel globalUnknown, OnDenied globalDenied,
                                             IdentityBundle bundle, String routingModeHeader) {
        UnknownModel unknown = UnknownModel.parse(
                bundle == null ? null : bundle.resolutionUnknownModel(), globalUnknown);
        OnDenied denied = OnDenied.parse(
                bundle == null ? null : bundle.resolutionOnDenied(), globalDenied);
        return new ResolutionPolicy(unknown, denied, routingModeHeader);
    }
}
