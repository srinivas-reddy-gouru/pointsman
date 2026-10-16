package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.identity.IdentityBundle;

import java.util.Locale;

/**
 * The effective resolution policy for ONE request: global {@code pointsman.resolution.*} defaults ⊕
 * the key's per-key overrides (nullable bundle fields; null = global) ⊕ the per-request
 * {@code X-Routing-Mode} header (D-S3-2, ruled: the header expresses per-request intent and wins
 * WITHIN E(r) — it cannot escape the set anyway).
 */
public record ResolutionPolicy(UnknownModel unknownModel, OnDenied onDenied, String routingModeHeader,
                               OmittedModel omittedModel) {

    /** Pre-omitted-model shape (16 Oct 2026): an omitted model is routed, as it always was. */
    public ResolutionPolicy(UnknownModel unknownModel, OnDenied onDenied, String routingModeHeader) {
        this(unknownModel, onDenied, routingModeHeader, OmittedModel.DEFAULT);
    }

    public ResolutionPolicy {
        omittedModel = omittedModel == null ? OmittedModel.DEFAULT : omittedModel;
    }

    /**
     * {@code pointsman.resolution.omitted-model} - what a request that names NO model gets (16 Oct 2026). A separate
     * question from an UNKNOWN name: no model means "choose for me".
     */
    public enum OmittedModel {
        /** Fail safe (default, and the only behaviour before this setting): the blank flow - the key's default model,
         *  then the semantic group match, then the smart-routing tier (when enabled and configured), then the cheapest
         *  allowed model. Always inside the key's allowed set, disclosed in X-Model-Resolution / X-Resolved-Model. */
        ROUTE,
        /** Fail fast: 400 {@code model_required}; nothing is served and nothing is billed. */
        REFUSE;

        public static final OmittedModel DEFAULT = ROUTE;

        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** Blank = the default; an unknown value REFUSES THE BOOT (a typo must not silently mean the other mode). */
        public static OmittedModel parse(String value) {
            if (value == null || value.isBlank()) {
                return DEFAULT;
            }
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "route" -> ROUTE;
                case "refuse" -> REFUSE;
                default -> throw new IllegalArgumentException("pointsman.resolution.omitted-model must be route or "
                        + "refuse, not '" + value + "'");
            };
        }
    }

    /** {@code pointsman.resolution.unknown-model} — what an unresolvable name becomes (REQ-S3-06). */
    public enum UnknownModel {
        /** Default: UNRESOLVABLE ≡ BLANK — collapse into the blank flow (availability by
         *  removing a special case). */
        FALLBACK_TO_ALLOWED,
        /** Ladder yes, blank-collapse no: unresolvable ⇒ 400 {@code model_unresolvable}. */
        RESOLVE_ONLY,
        /** Only exact ids accepted; anything else ⇒ 400. */
        REJECT;

        /**
         * The shipped default, and the only place it is written. The {@code @Value} site that
         * reads {@code pointsman.resolution.unknown-model} declares no literal of its own, so a
         * blank or absent property parses to this and any projection of the setting reads the
         * same constant. One value, one place.
         */
        public static final UnknownModel DEFAULT = FALLBACK_TO_ALLOWED;

        /** The spelling an operator writes in configuration, for display and round-tripping. */
        public String wireName() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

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

        /** The shipped default, written once - see {@link UnknownModel#DEFAULT}. */
        public static final OnDenied DEFAULT = REJECT;

        /** The spelling an operator writes in configuration. */
        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }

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
        return forKey(globalUnknown, globalDenied, OmittedModel.DEFAULT,
                bundle == null ? null : bundle.resolutionUnknownModel(),
                bundle == null ? null : bundle.resolutionOnDenied(), null, routingModeHeader);
    }

    /** As {@link #effective(UnknownModel, OnDenied, IdentityBundle, String)} with the global omitted-model mode. */
    public static ResolutionPolicy effective(UnknownModel globalUnknown, OnDenied globalDenied, OmittedModel omitted,
                                             IdentityBundle bundle, String routingModeHeader) {
        return forKey(globalUnknown, globalDenied, omitted,
                bundle == null ? null : bundle.resolutionUnknownModel(),
                bundle == null ? null : bundle.resolutionOnDenied(),
                bundle == null ? null : bundle.resolutionOmittedModel(), routingModeHeader);
    }

    /**
     * THE precedence, written once (16 Oct 2026): per field, the key's stored override over the gateway setting, plus the
     * request header. A null or unreadable stored value is the gateway setting. The request path (through the bundle
     * overloads above) and the admin read of a key's resolution ({@code GET /admin/keys/{id}/resolution}) both answer
     * through this one function, so a key's page cannot show a value its requests do not get.
     *
     * <p>V65: the omitted-model column is CHECK-constrained to route|refuse; a value that is somehow neither falls back to
     * the gateway setting rather than failing the request.
     */
    public static ResolutionPolicy forKey(UnknownModel globalUnknown, OnDenied globalDenied, OmittedModel globalOmitted,
                                          String keyUnknown, String keyDenied, String keyOmitted,
                                          String routingModeHeader) {
        UnknownModel unknown = UnknownModel.parse(keyUnknown, globalUnknown);
        OnDenied denied = OnDenied.parse(keyDenied, globalDenied);
        OmittedModel mode = globalOmitted;
        if (keyOmitted != null && !keyOmitted.isBlank()) {
            try {
                mode = OmittedModel.parse(keyOmitted);
            } catch (IllegalArgumentException e) {
                mode = globalOmitted;
            }
        }
        return new ResolutionPolicy(unknown, denied, routingModeHeader, mode);
    }

    /** Whether a stored key value is one this policy READS (so the key, not the gateway, decides that field). */
    public static boolean readsUnknownModel(String stored) {
        return UnknownModel.parse(stored, null) != null;
    }

    public static boolean readsOnDenied(String stored) {
        return OnDenied.parse(stored, null) != null;
    }

    public static boolean readsOmittedModel(String stored) {
        if (stored == null || stored.isBlank()) {
            return false;
        }
        try {
            OmittedModel.parse(stored);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
