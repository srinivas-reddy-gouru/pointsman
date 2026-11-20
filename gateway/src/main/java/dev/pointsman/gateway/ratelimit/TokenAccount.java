package dev.pointsman.gateway.ratelimit;

import java.util.EnumSet;
import java.util.Set;

/**
 * One request's token accounting, computed once and shared by everything that must agree about it
 * (September 2026 review, the token-counting round).
 *
 * <h2>Why this exists</h2>
 * The context filter counted message text; the budget reservation counted message text plus tool
 * definitions. On a request carrying an 8,000-character tool schema the two differed threefold, so
 * whether the request was admitted depended on which check happened to look. A gateway may be
 * imprecise about tokens. It may not be imprecise in two different ways at once.
 *
 * <h2>Why a bare integer is not enough</h2>
 * The number is worthless to a caller who cannot tell an exact count from a guess, and worse than
 * worthless to a strict admission mode, which must know whether "fits" was proved or assumed. So
 * every result carries {@link Kind} and the {@link Component}s it actually covers. An exact text
 * count with estimated framing is an ESTIMATE of the request, not an exact count of it: the kind
 * describes the WEAKEST link, never the strongest.
 */
public record TokenAccount(long promptTokens, long reservedOutput, boolean outputExplicit,
                           Kind kind, Set<Component> covered, String method) {

    /** How much the number can be trusted, weakest link first. */
    public enum Kind {
        /** Counted with the model's own tokenizer, and every component is covered. */
        EXACT_FOR_TOKENIZER,
        /** Provably not less than the truth. Safe to admit on, never safe to refuse on. */
        UPPER_BOUND,
        /** Calibrated, unbounded either way. Fine for routing, not a guarantee. */
        ESTIMATE,
        /** No usable number. A mode that requires proof must refuse; one that does not may pass. */
        UNKNOWN
    }

    /** What the number actually accounts for. Anything absent is simply not in it. */
    public enum Component { TEXT, FRAMING, TOOLS, MEDIA }

    public TokenAccount {
        covered = covered == null || covered.isEmpty()
                ? Set.of() : Set.copyOf(EnumSet.copyOf(covered));
        kind = kind == null ? Kind.UNKNOWN : kind;
    }

    /** Input plus the output this request has reserved: what a shared window must hold. */
    public long total() {
        return promptTokens + reservedOutput;
    }

    /**
     * The output to require room for on a model with this window and output ceiling.
     *
     * <p>The distinction that matters: a cap the CALLER sent is a contract and is never quietly
     * shrunk to make a request fit, so it is required in full and the request is refused if it
     * does not fit. A cap the GATEWAY assumed because the caller sent none is not a promise to
     * anybody, so it is bounded by what the model could actually produce. Reserving a flat 4,096
     * against a model whose entire window is 1,000 is not caution, it is arithmetic nobody meant.
     */
    public long requiredOutput(Integer window, Integer maxOutput) {
        if (outputExplicit) {
            return reservedOutput;
        }
        long bounded = reservedOutput;
        if (maxOutput != null) {
            bounded = Math.min(bounded, maxOutput);
        }
        if (window != null) {
            bounded = Math.min(bounded, Math.max(0, window - promptTokens));
        }
        return bounded;
    }

    /** Whether the number is strong enough for a mode that must not admit on an assumption. */
    public boolean proves() {
        return kind == Kind.EXACT_FOR_TOKENIZER || kind == Kind.UPPER_BOUND;
    }

    /** For a log line or a header: {@code estimate(text,tools) via chars/4}. */
    public String describe() {
        return kind.name().toLowerCase(java.util.Locale.ROOT)
                + covered.stream().map(c -> c.name().toLowerCase(java.util.Locale.ROOT))
                        .sorted().toList()
                + " via " + method;
    }
}
