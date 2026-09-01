package dev.pointsman.gateway.routing;

import java.util.List;

/**
 * The single export of Stage 3 (REQ-S3-10): downstream stages consume THIS object — the raw
 * request string never travels past resolution, and {@code request.withModel(...)} is no longer
 * the hand-off mechanism (the LiteLLM #8780 body-vs-URL class: there is no "later stage re-reads
 * the original field" because the original field is not the carrier).
 *
 * <p>Exactly one of five shapes (S3 contract). Postcondition: any {@link Target}/{@link RouteSet}
 * member ∈ E(r) — enforced by construction inside {@code ModelResolver} (the resolver has no API
 * that can return a model outside E(r); the {@link Denied} evidence field is the one deliberate
 * exception, REQ-S3-05).
 */
public sealed interface ResolutionOutcome
        permits ResolutionOutcome.Target, ResolutionOutcome.RouteSet, ResolutionOutcome.Denied,
                ResolutionOutcome.NoCapable, ResolutionOutcome.UnservableStrict {

    /** How the outcome resolved — extends the pre-slice enum; surfaced in X-Model-Resolution,
     *  span attributes, and the resolution counter (closed set — cardinality budget). */
    enum Reason {
        EXACT, ALIAS, REDIRECT, NORMALIZED, PREFIX,
        TIER, SEMANTIC, DEFAULT, SMART, FALLBACK, SUBSTITUTED
    }

    /** The S10 disclosure record: requested → resolved and the reason chain, fully populated at
     *  resolution time so stage 10 only emits (REQ-S3-04). */
    record Disclosure(String requested, String resolved, List<Reason> reasonChain) {
        public Disclosure {
            reasonChain = reasonChain == null ? List.of() : List.copyOf(reasonChain);
        }

        /** The header/attribute value, e.g. {@code prefix} or {@code fallback,smart}. */
        public String reasonString() {
            return String.join(",", reasonChain.stream()
                    .map(r -> r.name().toLowerCase(java.util.Locale.ROOT)).toList());
        }
    }

    Disclosure disclosure();

    /** A concrete model — the strategy may pick only among THIS model's deployments (inv. 10). */
    record Target(String modelId, Reason reason, Disclosure disclosure) implements ResolutionOutcome { }

    /**
     * A delegated choice (tier / semantic group / blank / unresolvable-fallback): the router picks
     * among {@code eligible} — already ∩ E(r), deterministically ordered (REQ-S3-09; strategy
     * randomness lives in stage 7, never here).
     */
    record RouteSet(String tierOrGroup, List<String> eligible, Reason reason, Disclosure disclosure,
                    /** Cosine similarity when {@code reason == SEMANTIC}, else null. Threaded so
                     *  the controller can DISCLOSE it (X-Semantic-Score) - the only evidence an
                     *  operator has for tuning the semantic threshold, and it was computed and
                     *  discarded at this seam until 2026-09-01. */
                    Double semanticScore)
            implements ResolutionOutcome {
        public RouteSet {
            eligible = List.copyOf(eligible);
        }

        /** Pre-score arity: every non-semantic construction site. */
        public RouteSet(String tierOrGroup, List<String> eligible, Reason reason, Disclosure disclosure) {
            this(tierOrGroup, eligible, reason, disclosure, null);
        }
    }

    /**
     * Evident intent outside the contract (REQ-S3-05): the name resolves to a real catalog model
     * that A\* excludes. 403 {@code model_not_allowed} under {@code on-denied: reject} — never
     * laundered into an in-set answer.
     */
    record Denied(String requested, String catalogModel, Disclosure disclosure)
            implements ResolutionOutcome { }

    /**
     * The request demands what no eligible model provides. {@code namedModel} non-null = the
     * caller named an ALLOWED model that fails requires(r) (their request shape is the problem,
     * not permissions — the DENIED-vs-NO_CAPABLE distinction); null = E(r) itself is empty
     * (REQ-S3-08). Always 400, never substituted (D-S3-4).
     */
    record NoCapable(List<String> missingCapabilities, String namedModel, Disclosure disclosure)
            implements ResolutionOutcome {
        public NoCapable {
            missingCapabilities = List.copyOf(missingCapabilities);
        }
    }

    /** Strict modes only ({@code reject}/{@code resolve-only}): unresolvable ⇒ 400, never smart-routed. */
    record UnservableStrict(String requested, Disclosure disclosure) implements ResolutionOutcome { }
}
