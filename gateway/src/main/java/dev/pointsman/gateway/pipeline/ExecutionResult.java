package dev.pointsman.gateway.pipeline;

import dev.pointsman.gateway.api.dto.Usage;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * ONE settlement value, carried from the point a provider call completes to every consumer of
 * what it cost: the rate counters, the budget reconcile, the ledger row, the metrics and the
 * reward path (September 2026 review, slice 2; rulings R1 and R2).
 *
 * <p>Before this record the controller inferred financial truth from side signals - it read the
 * {@code X-Cache} response header back to decide whether a request had cost anything, and the
 * presence of a routing capture to decide the provider label - and three defects shared that
 * cause: an output-stage guardrail block refunded to zero what the provider had already billed; a
 * stream that completed with content but no usage chunk settled the ledger and the counters at
 * zero; a single-flight follower wrote its own positive-cost row for a call it never made. The
 * value is built where the money is known and read everywhere else.
 *
 * @param servedModel          the model that answered (the served id, never the requested one)
 * @param providerCredentialId the outbound key that paid; null when the provider expresses none,
 *                             on a cache hit, and on a coalesced follower (it paid nothing)
 * @param attemptId            the provider attempt this settles, minted when the call completes and
 *                             before any output transformation; a follower carries its LEADER's;
 *                             null on a cache hit
 * @param origin               what this is a record of: see {@link Origin}
 * @param promptTokens         the prompt side, observed or estimated per {@link #provenance()}
 * @param completionTokens     the completion side, likewise
 * @param cost                 what the provider was paid for THIS attempt; ZERO for a cache hit
 *                             and for a follower, whose leader's row carries the spend
 * @param provenance           whether the counts came from the provider or from this gateway
 * @param usage                the provider's usage object when one was reported (it carries the
 *                             cache-read and cache-write split the pricing reads), else null
 * @param servedProvider       N5: the provider DEPLOYMENT whose send this settles, recorded by the router at
 *                             dispatch - never re-derived from the registry's owner of the model. A coalesced
 *                             follower carries its leader's (the answer came from that send; the spend is the
 *                             leader's row's); a cache hit carries null (no provider served it)
 */
public record ExecutionResult(String servedModel, UUID providerCredentialId, UUID attemptId,
                              Origin origin, int promptTokens, int completionTokens,
                              BigDecimal cost, Provenance provenance, Usage usage, String servedProvider) {

    /** Pre-N5 shape: no recorded deployment (unit callers without a routing capture). */
    public ExecutionResult(String servedModel, UUID providerCredentialId, UUID attemptId, Origin origin,
                           int promptTokens, int completionTokens, BigDecimal cost, Provenance provenance,
                           Usage usage) {
        this(servedModel, providerCredentialId, attemptId, origin, promptTokens, completionTokens, cost, provenance,
                usage, null);
    }

    /** Whose provider call this row describes. Written to {@code usage_events.origin}. */
    public enum Origin {
        /** This request made its own provider call; {@link #cost()} IS provider spend. */
        UPSTREAM,
        /** A single-flight follower that shared a leader's answer: a delivery, not a call. */
        COALESCED,
        /** Served from the semantic cache: no provider call. */
        CACHE
    }

    /** Where the token counts came from. Written to {@code usage_events.usage_provenance}. */
    public enum Provenance {
        /** The provider reported them. */
        OBSERVED,
        /** This gateway computed them: a stream that completed without a usage chunk, or an
         *  unsettled stream charged its prompt estimate. Never to be read as a provider report. */
        ESTIMATED,
        /** Nothing is known: a response with no usage object at all, or a failure that billed nothing. */
        UNKNOWN
    }

    public ExecutionResult {
        if (cost == null) {
            cost = BigDecimal.ZERO;
        }
    }

    /** A completed provider call. Usage null means the provider reported nothing: UNKNOWN, zero. */
    public static ExecutionResult upstream(String servedModel, UUID providerCredentialId, UUID attemptId,
                                           Usage usage, BigDecimal cost) {
        return upstream(servedModel, null, providerCredentialId, attemptId, usage, cost);
    }

    /** N5: a completed provider call, naming the deployment the router dispatched it to. */
    public static ExecutionResult upstream(String servedModel, String servedProvider, UUID providerCredentialId,
                                           UUID attemptId, Usage usage, BigDecimal cost) {
        if (usage == null) {
            return new ExecutionResult(servedModel, providerCredentialId, attemptId, Origin.UPSTREAM,
                    0, 0, BigDecimal.ZERO, Provenance.UNKNOWN, null, servedProvider);
        }
        return new ExecutionResult(servedModel, providerCredentialId, attemptId, Origin.UPSTREAM,
                usage.promptTokens(), usage.completionTokens(), cost, Boolean.TRUE.equals(usage.estimated()) ? Provenance.ESTIMATED : Provenance.OBSERVED, usage,
                servedProvider);
    }

    /** A completed provider call whose usage this gateway had to compute. */
    public static ExecutionResult estimated(String servedModel, UUID providerCredentialId, UUID attemptId,
                                            long promptTokens, long completionTokens, BigDecimal cost) {
        return estimated(servedModel, null, providerCredentialId, attemptId, promptTokens, completionTokens, cost);
    }

    /** N5: the same, naming the deployment. */
    public static ExecutionResult estimated(String servedModel, String servedProvider, UUID providerCredentialId,
                                            UUID attemptId, long promptTokens, long completionTokens,
                                            BigDecimal cost) {
        return new ExecutionResult(servedModel, providerCredentialId, attemptId, Origin.UPSTREAM,
                (int) promptTokens, (int) completionTokens, cost, Provenance.ESTIMATED, null, servedProvider);
    }

    /** A cache hit: the cached copy's counts, no attempt, no spend. */
    public static ExecutionResult cache(String servedModel, Usage usage) {
        return new ExecutionResult(servedModel, null, null, Origin.CACHE,
                usage == null ? 0 : usage.promptTokens(), usage == null ? 0 : usage.completionTokens(),
                BigDecimal.ZERO, usage == null ? Provenance.UNKNOWN
                        : Boolean.TRUE.equals(usage.estimated()) ? Provenance.ESTIMATED : Provenance.OBSERVED, usage);
    }

    /** This same result as seen by a single-flight FOLLOWER: the delivery is real (the tokens
     *  reached the caller), the spend is the leader's, the attempt id is the leader's. */
    public ExecutionResult asCoalesced() {
        return new ExecutionResult(servedModel, null, attemptId, Origin.COALESCED,
                promptTokens, completionTokens, BigDecimal.ZERO, provenance, usage, servedProvider);
    }

    /** The provider's own total when it reported one (a leader and its followers agree on it,
     *  reasoning tokens included), else the two sides summed. */
    public long totalTokens() {
        return usage != null ? usage.totalTokens() : (long) promptTokens + completionTokens;
    }

    /** Whether this request's own provider call is what is being settled. */
    public boolean upstream() {
        return origin == Origin.UPSTREAM;
    }

}
