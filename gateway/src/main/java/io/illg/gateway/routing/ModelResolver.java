package io.illg.gateway.routing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

// Fuzzy threshold: 2 edits covers single-character typos and one transposition; 3 starts producing false positives
// on short model names (e.g. "opus-4" → "opus-48" at distance 1, but also "opus-44" etc. at distance 1).
// The threshold is intentionally not configurable — the on/off toggle is sufficient; wrong fuzzy matches
// are hard for operators to debug.

/**
 * The front door: turns any requested model string — known, deprecated, versioned, unknown, or
 * <em>absent</em> — into a routable target, and aims never to fail with "unknown model". This is the
 * Core resolution ladder (see {@code docs/routing-model.md} §R3.5): blank → alias → exact → prefix →
 * default-tier → pass-through.
 *
 * <p>Every result records <em>how</em> it resolved ({@link Reason}) so the controller can echo it back
 * in {@code X-Resolved-Model} and the audit log — resolution is never silent. The resolver only ever
 * maps to a model the operator configured; it never invents one. For an unknown model it also infers
 * the provider <em>family</em> (from the routing rules) as a soft {@code preferredProvider}, so a tier
 * keeps the request in-family when it can.
 */
@Component
public class ModelResolver {

    private static final Logger log = LoggerFactory.getLogger(ModelResolver.class);

    /** How a request resolved — surfaced for transparency. */
    public enum Reason {
        /** No model supplied and no default tier configured → the controller returns a 400. */
        BLANK,
        /** The requested name is a known model or group, used as-is. */
        EXACT,
        /** A deprecated/short id mapped to its canonical model via the alias map. */
        ALIAS,
        /** A versioned/suffixed id mapped to the known model it extends (longest prefix). */
        PREFIX,
        /**
         * Routed to the known model sharing the longest common prefix — catches near-family inputs
         * ({@code gpt-4-mini-2024-07-18} → {@code gpt-4o-mini}) where the exact startsWith check fails.
         */
        FAMILY,
        /** A typo within edit-distance 2 was corrected to the closest known model ({@code gpt-4o-minii → gpt-4o-mini}). */
        FUZZY,
        /** Unknown or absent → entered at the configured {@code default-tier} (cheapest; capability escalates up). */
        DEFAULT,
        /** Unknown, with no default tier configured → passed through to the provider-by-rules path. */
        PASSTHROUGH
    }

    /**
     * @param model             the model (or group) to route with
     * @param reason            how it was resolved
     * @param original          the caller's original input when it differs from {@code model} (else {@code null})
     * @param preferredProvider the inferred provider family for an unknown model — a soft preference a tier
     *                          uses to stay in-family ({@code null} when there is no preference)
     */
    public record Resolution(String model, Reason reason, String original, String preferredProvider) {
        public boolean rewritten() {
            return original != null && !original.equals(model);
        }
    }

    private static final int FUZZY_MAX_DISTANCE = 2;

    private final ModelAliasResolver aliasResolver;
    private final ModelCatalog catalog;
    private final RouterStrategy routerStrategy;
    /** The group an unknown/absent model enters at — cheapest tier (cost-safe); capability escalates it up. Optional. */
    private final String defaultTier;
    /** When true, longest-common-prefix family match fires before the fuzzy rung. Off by default. */
    private final boolean commonPrefixEnabled;
    /** Minimum shared characters for the common-prefix rung to fire. Default 5. */
    private final int minSharedPrefix;
    /** When true, typo correction via Levenshtein (≤2 edits) fires before the default-tier rung. Off by default. */
    private final boolean fuzzyEnabled;

    public ModelResolver(ModelAliasResolver aliasResolver, ModelCatalog catalog, RouterStrategy routerStrategy,
                         @Value("${illg.routing.default-tier:}") String defaultTier,
                         @Value("${illg.routing.resolution.common-prefix:false}") boolean commonPrefixEnabled,
                         @Value("${illg.routing.resolution.min-shared-prefix:5}") int minSharedPrefix,
                         @Value("${illg.routing.resolution.fuzzy:false}") boolean fuzzyEnabled) {
        this.aliasResolver = aliasResolver;
        this.catalog = catalog;
        this.routerStrategy = routerStrategy;
        this.defaultTier = (defaultTier == null || defaultTier.isBlank()) ? null : defaultTier.trim();
        this.commonPrefixEnabled = commonPrefixEnabled;
        this.minSharedPrefix = minSharedPrefix;
        this.fuzzyEnabled = fuzzyEnabled;
    }

    public Resolution resolve(String requested) {
        // No model (null / "" / whitespace are all "absent"). Route to the default tier if configured
        // (the gateway picks, cost-safe); otherwise signal BLANK → the controller returns a 400.
        if (requested == null || requested.isBlank()) {
            if (haveDefaultTier()) {
                return new Resolution(defaultTier, Reason.DEFAULT, "", null);
            }
            return new Resolution(requested, Reason.BLANK, null, null);
        }

        String model = requested.strip();   // tolerate surrounding whitespace (a common client bug)
        String canonical = aliasResolver.resolve(model);
        boolean aliased = !canonical.equals(model);

        if (catalog.isKnown(canonical)) {
            return new Resolution(canonical, aliased ? Reason.ALIAS : Reason.EXACT, aliased ? model : null, null);
        }

        Optional<String> prefix = catalog.longestKnownPrefix(canonical);
        if (prefix.isPresent()) {
            log.debug("Resolved model '{}' to known '{}' by prefix", model, prefix.get());
            return new Resolution(prefix.get(), Reason.PREFIX, model, null);
        }

        // Family prefix: longest common prefix ≥ minSharedPrefix chars (opt-in). Catches inputs like
        // gpt-4-mini-2024-07-18 → gpt-4o-mini where the model name diverges but shares a meaningful stem.
        // Longer/more-specific known model wins ties. Never returns group names (not in the model set).
        if (commonPrefixEnabled) {
            Optional<String> family = catalog.longestCommonPrefixMatch(canonical, minSharedPrefix);
            if (family.isPresent()) {
                log.debug("Resolved model '{}' to '{}' by common prefix (min={})", model, family.get(), minSharedPrefix);
                return new Resolution(family.get(), Reason.FAMILY, model, null);
            }
        }

        // Fuzzy: typo correction (opt-in). Levenshtein ≤ 2 edits against the concrete-model set only —
        // never against group names (wrong fuzzy → wrong tier is worse than passthrough).
        if (fuzzyEnabled) {
            Optional<String> fuzzy = catalog.fuzzyMatch(canonical, FUZZY_MAX_DISTANCE);
            if (fuzzy.isPresent()) {
                log.debug("Resolved model '{}' to '{}' by fuzzy match (distance ≤ {})", model, fuzzy.get(), FUZZY_MAX_DISTANCE);
                return new Resolution(fuzzy.get(), Reason.FUZZY, model, null);
            }
        }

        // Unknown. Infer the provider family from the routing rules (gpt-* → openai, claude-* → anthropic,
        // …) as a SOFT preference. "Cost mode": enter the cheapest configured tier rather than guessing a
        // model, and let the request's real CAPABILITY needs escalate it up. We deliberately do NOT run a
        // complexity classifier here — that over-escalates and adds latency; the bandit learns complexity.
        String family = routerStrategy.selectProvider(canonical);
        if (haveDefaultTier()) {
            return new Resolution(defaultTier, Reason.DEFAULT, model, family);
        }

        // No default tier → pass through to provider-by-rules (it already routes to the family primary).
        return new Resolution(canonical, Reason.PASSTHROUGH, aliased ? model : null, null);
    }

    private boolean haveDefaultTier() {
        return defaultTier != null && catalog.isKnown(defaultTier);
    }
}
