package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.pipeline.ExecutionResult;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * Writes one {@link UsageEvent} per billable data-plane request — the append-only ledger that budgets
 * (the fail-closed {@code LedgerBudgetOracle}), the dashboard, and per-arm reward roll up from. The row
 * is scoped by the identity bundle's org/app/user/key chain.
 *
 * <p>With a configured UsageJournal, records are fsynced on the caller thread and replayed to
 * Postgres idempotently. Without a journal, the legacy async writer is explicitly best effort. {@code cost}
 * is the <b>same</b> value the Redis budget counter was charged (passed from the controller's reconcile
 * point, never recomputed), so the durable ledger and the live counter agree by construction. A cache
 * hit records zero cost (no provider spend) but is still logged for analytics.
 */
@Service
public class UsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(UsageRecorder.class);

    private final UsageEventRepository usageEvents;
    private final ModelRegistry registry;
    private UsageJournal journal;
    private UsageAsyncWriter asyncWriter;
    /** Slice S3: the settlement's delivery transaction (the reservation manifest) and its failure counters. */
    private volatile SettlementDelivery delivery;
    private io.micrometer.core.instrument.Counter deliveryFailures;
    private io.micrometer.core.instrument.Counter deliveryHeld;
    private static final dev.pointsman.gateway.observability.RateLimitedLog DELIVERY_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);

    @org.springframework.beans.factory.annotation.Autowired
    public void configureDelivery(UsageJournal journal, UsageAsyncWriter asyncWriter) {
        this.journal = journal;
        this.asyncWriter = asyncWriter;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void configureSettlement(SettlementDelivery delivery, io.micrometer.core.instrument.MeterRegistry meters) {
        this.delivery = delivery;
        this.deliveryFailures = meters.counter("gateway.usage.settlement.delivery_failures");
        this.deliveryHeld = meters.counter("gateway.usage.settlement.evidence_held");
    }

    /**
     * Bounded-journal round (28 Sep 2026, R8): secures the client request's journal identity - its request intent,
     * the same record a provider send writes at its first dispatch - BEFORE a settlement that makes no provider send
     * (a cache hit, a coalesced delivery) marks anything settled. That settlement's row is otherwise the request's
     * FIRST journal record: a new identity the journal may refuse at admission after the admission had already
     * reconciled, which stranded the reservation (l7bj-1: all 413 refused cache hits left their 826 manifest rows ADMITTED,
     * and the counters held their 1,018,045 micros). Throws
     * {@link UsageJournal.JournalUnavailableException}; a no-op without the journal or a request id, or when the
     * request already holds its intent.
     */
    public void secureRequestIdentity(IdentityBundle bundle, RequestIdentity identity, String model, String provider) {
        if (bundle == null || journal == null || !journal.enabled()) return;
        // N5: the delivery's own provider (a coalesced follower's leader; null for a cache hit), never the registry's
        journal.beginRequest(bundle, identity, model, provider);
    }

    /** V52: a settled provider send. Durable only with the journal: without it dispatch records are not kept. */
    public void settleDispatch(ProviderDispatch settled) {
        if (settled != null && journal != null && journal.enabled()) journal.settleDispatch(settled);
    }

    /**
     * Slice S3's order for a row that settles a manifest reservation (design section 6b): S0 the journal's settled
     * record, fsynced, WITH the reservation block; S1 the one delivery transaction - the row, the charges, SETTLED -
     * idempotent on the event id; S2 the record removed. A failed S1 leaves the record, counted here, and the
     * journal's replay re-runs S1. A row that settles nothing takes the path it always took.
     */
    private void persist(UsageEvent event) {
        if (journal != null && journal.enabled()) {
            journal.append(event);                                                       // S0
            SettlementDelivery deliver = delivery;
            if (event.getSettlement() != null && deliver != null && deliver.enabled()) {
                try {
                    if (deliver.deliver(event, usageEvents) == SettlementDelivery.Result.EVIDENCE_HELD) {   // S1
                        deliveryHeld.increment();   // the record stays: it is the evidence for rows that are gone
                    } else {
                        journal.delivered(event.getEventId());                           // S2
                    }
                } catch (RuntimeException failure) {
                    deliveryFailures.increment();
                    String suffix = DELIVERY_LOG.allow("deliver");
                    if (suffix != null) {
                        log.warn("settlement delivery failed for event {} (the journal record stays; replay re-runs it):"
                                + " {}: {}{}", event.getEventId(), failure.getClass().getName(), failure.getMessage(), suffix);
                    }
                }
            }
        }
        else if (asyncWriter != null) asyncWriter.save(event);
        else usageEvents.save(event); // direct unit callers
    }

    /** Slice S3: a row that settles a manifest reservation carries it into the journal (never into a column). A block
     *  on a row without a request identity would have no stable event id to replay under, so it is refused loudly. */
    private static UsageEvent settling(UsageEvent event, SettlementReservation reservation) {
        if (reservation != null) {
            if (event.getRequestId() == null) {
                // Unreachable by construction (the engine prepares no manifest without a request identity); if it ever
                // happens the ROW still lands and the block is refused loudly rather than journaled under an id that
                // no replay could match.
                log.error("a settlement reservation arrived on a row without a request identity; the row is written,"
                        + " the reservation block is NOT journaled (tag {}, {} counter(s))", reservation.tag, reservation.counters.size());
                return event;
            }
            event.settlement(reservation);
        }
        return event;
    }

    /** V52: every row a client request writes carries that request's identity. */
    private static UsageEvent stamped(UsageEvent event, RequestIdentity identity) {
        if (identity != null) {
            event.requestIdentity(identity.requestId(), identity.clientRequestId());
        }
        return event;
    }


    public UsageRecorder(UsageEventRepository usageEvents, ModelRegistry registry) {
        this.usageEvents = usageEvents;
        this.registry = registry;
    }

    /** Pre-tracing signature (tests, callers without a trace) — records with no trace correlation. */
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost, boolean cacheHit) {
        recordNewPath(bundle, model, usage, cost, cacheHit, null, null);
    }

    /** Pre-Phase-A signature (existing tests/callers) — success row, no latency. */
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost,
                              boolean cacheHit, String traceId) {
        recordNewPath(bundle, model, usage, cost, cacheHit, traceId, null);
    }

    /**
     * {@code traceId} is the request's trace (null when tracing is off), computed by the caller on
     * the request thread — this method runs {@link Async @Async} where no trace context exists.
     * "Store nothing but correlate everything": the spend row deep-links to its trace in whatever
     * backend the operator runs.
     */
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost,
                              boolean cacheHit, String traceId, Long latencyMs) {
        recordNewPath(bundle, model, usage, cost, cacheHit, traceId, latencyMs, null);
    }

    /**
     * Arc G: the same write, naming the OUTBOUND pool member that served it.
     *
     * <p>{@code providerCredentialId} is read by the CALLER off the per-request
     * {@code RoutingOutcome.Capture}, for the same reason {@code traceId} and {@code latencyMs}
     * are computed there — this method runs {@link Async @Async}, and on the streaming path the
     * caller itself is already on a Reactor thread where the request's ThreadLocals are empty. The
     * router also puts the member in MDC for the adapter to read, and MDC is precisely the carrier
     * that would not survive either hop.
     *
     * <p>Null when the provider expresses no addressable credential, which is honest rather than
     * convenient: inventing an id there would destroy the meaning of a null row.
     */
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost,
                              boolean cacheHit, String traceId, Long latencyMs,
                              java.util.UUID providerCredentialId) {
        if (bundle == null) {
            return;
        }
        try {
            int prompt = usage != null ? usage.promptTokens() : 0;
            int completion = usage != null ? usage.completionTokens() : 0;
            int total = usage != null ? usage.totalTokens() : prompt + completion;
            BigDecimal spend = cacheHit || cost == null ? BigDecimal.ZERO : cost;   // a cache hit incurs no spend
            persist(new UsageEvent(
                    bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                    model, providerName(model),
                    prompt, completion, total, spend, cacheHit, traceId,
                    200, null, latencyMs, providerCredentialId));
        } catch (UsageJournal.JournalUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Usage recording failed (non-fatal): {}", e.getMessage());
        }
    }

    /**
     * THE write since the September 2026 review: one row from one {@link ExecutionResult}, the
     * value built where the money was known. Origin, attempt and provenance come off the value;
     * the spend is the value's cost only when the value is this request's own provider call (a
     * cache hit and a coalesced follower carry zero, and say why in {@code origin}). {@code status}
     * and {@code errorType} are the CLIENT's outcome, which can be a 400 on a row that still
     * carries what the provider billed: an output-stage guardrail block (ruling R2).
     */
    public void record(IdentityBundle bundle, ExecutionResult result, int status, String errorType,
                       String traceId, Long latencyMs) {
        record(bundle, RequestIdentity.NONE, result, status, errorType, traceId, latencyMs);
    }

    /** The same write, carrying the client request's identity (V52). */
    public void record(IdentityBundle bundle, RequestIdentity identity, ExecutionResult result, int status,
                       String errorType, String traceId, Long latencyMs) {
        record(bundle, identity, result, status, errorType, traceId, latencyMs, null);
    }

    /** Slice S3: the same write, settling {@code reservation} (the count's ADMITTED manifest rows, or null). */
    public void record(IdentityBundle bundle, RequestIdentity identity, ExecutionResult result, int status,
                       String errorType, String traceId, Long latencyMs, SettlementReservation reservation) {
        if (bundle == null || result == null) {
            return;
        }
        try {
            persist(settling(stamped(new UsageEvent(
                    bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                    result.servedModel(),
                    // N5: the deployment the router dispatched to, carried on the value - never re-derived from the
                    // registry's owner of the model (one model behind two providers is two deployments)
                    result.servedProvider(),
                    result.promptTokens(), result.completionTokens(), (int) result.totalTokens(),
                    result.upstream() ? result.cost() : BigDecimal.ZERO,
                    result.origin() == ExecutionResult.Origin.CACHE, traceId,
                    status, errorType, latencyMs, result.providerCredentialId(),
                    result.origin().name(), result.attemptId(), result.provenance().name()), identity), reservation));
        } catch (UsageJournal.JournalUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Usage recording failed (non-fatal): {}", e.getMessage());
        }
    }

    /**
     * Phase A: ONE row per terminally-FAILED client request — final status, the existing error
     * grammar (envelope code → type), the uniform latency. Tokens 0 and cost 0 (ruled: billed
     * amounts — a failure billed nothing; never invented usage). Same {@link Async @Async}
     * fail-safe as the success path: recording can never affect the response (P99 untouched).
     * Pre-identity failures never reach here — no bundle, no org, not recorded (the boundary).
     *
     * <p><b>No outbound-credential attribution here, deliberately.</b> A failure row carries zero
     * tokens and zero cost by the ruling above, so there is no spend to attribute; naming a key on
     * a row that charged nothing would put rows in the per-key sum that add nothing to it, and the
     * ladder's per-attempt story — including which keys were tried and failed — already lives in
     * traces rather than in this table.
     */
    /** The error type an unsettled row carries, and the string an operator filters on. */
    /** PF-AO-2: terminal outcomes of a committed stream (usage_events.error_type, never an HTTP status). */
    public static final String CLIENT_CANCELLED = "client_cancelled";
    public static final String STREAM_TIMEOUT = "stream_timeout";
    public static final String STREAM_CANCELLED = "stream_cancelled";
    public static final String UPSTREAM_TRUNCATED = "upstream_stream_truncated";

    public static final String SETTLEMENT_UNAVAILABLE = "settlement_unavailable";

    /**
     * ONE row for a request the provider was paid for and this gateway could not observe.
     *
     * <p><b>Why this is not {@link #recordFailure}.</b> That method writes zero tokens and zero cost
     * by a ruling that still holds for what it covers: a failure billed nothing, and inventing usage
     * on it would put fiction in the spend table. This case is the opposite one. The provider began
     * generating - inference had started, which is the point at which vendors charge and say they
     * charge - and the usage frame never arrived, either because the client went away or because
     * the stream broke before a chunk could be decoded. Settlement did not find zero; settlement
     * could not happen, and those are different facts.
     *
     * <p><b>What the amounts are.</b> The PROMPT estimate and nothing else. The prompt was certainly
     * transmitted, so charging it is conservative in the tenant's favour while still not free, and
     * it is the same number the budget gate already charges on this path - so the ledger, the rate
     * counters and the budget say one thing instead of three.
     *
     * <p><b>Marked, never silent.</b> {@code error_type} carries {@value #SETTLEMENT_UNAVAILABLE},
     * which the observe requests page and the analytics error breakdown already read, so a charge
     * for a request with no visible output is explicable from surfaces that exist rather than from
     * a column nothing queries. The status stays 200: the client was served, or served itself away.
     */
    public void recordUnsettled(IdentityBundle bundle, String model, int promptTokens,
                                BigDecimal cost, Long latencyMs, String traceId,
                                java.util.UUID providerCredentialId) {
        recordUnsettled(bundle, model, promptTokens, cost, latencyMs, traceId, providerCredentialId, null);
    }

    public void recordUnsettled(IdentityBundle bundle, String model, int promptTokens,
                                BigDecimal cost, Long latencyMs, String traceId,
                                java.util.UUID providerCredentialId, java.util.UUID attemptId) {
        recordUnsettled(bundle, model, promptTokens, cost, latencyMs, traceId, providerCredentialId, attemptId,
                RequestIdentity.NONE);
    }

    /** The same write, carrying the client request's identity (V52). */
    public void recordUnsettled(IdentityBundle bundle, String model, int promptTokens,
                                BigDecimal cost, Long latencyMs, String traceId,
                                java.util.UUID providerCredentialId, java.util.UUID attemptId,
                                RequestIdentity identity) {
        recordUnsettled(bundle, model, promptTokens, cost, latencyMs, traceId, providerCredentialId, attemptId,
                identity, 200);
    }

    /** D-A5: the same write with the status the CLIENT received (a stream that broke before any chunk may have
     *  answered the client with an error status; the row must not claim 200). */
    public void recordUnsettled(IdentityBundle bundle, String model, int promptTokens,
                                BigDecimal cost, Long latencyMs, String traceId,
                                java.util.UUID providerCredentialId, java.util.UUID attemptId,
                                RequestIdentity identity, int clientStatus) {
        recordUnsettled(bundle, model, promptTokens, cost, latencyMs, traceId, providerCredentialId, attemptId, identity,
                clientStatus, null);
    }

    /** Slice S3: the same write, settling {@code reservation} at the estimate the row carries. */
    public void recordUnsettled(IdentityBundle bundle, String model, int promptTokens,
                                BigDecimal cost, Long latencyMs, String traceId,
                                java.util.UUID providerCredentialId, java.util.UUID attemptId,
                                RequestIdentity identity, int clientStatus, SettlementReservation reservation) {
        recordUnsettled(bundle, model, null, promptTokens, cost, latencyMs, traceId, providerCredentialId, attemptId,
                identity, clientStatus, reservation);
    }

    /** N5: the same write, naming the deployment whose stream was subscribed. */
    public void recordUnsettled(IdentityBundle bundle, String model, String provider, int promptTokens,
                                BigDecimal cost, Long latencyMs, String traceId,
                                java.util.UUID providerCredentialId, java.util.UUID attemptId,
                                RequestIdentity identity, int clientStatus, SettlementReservation reservation) {
        if (bundle == null) {
            return;
        }
        try {
            persist(settling(stamped(new UsageEvent(
                    bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                    model, provider,
                    promptTokens, 0, promptTokens, cost, false, traceId,
                    clientStatus, SETTLEMENT_UNAVAILABLE, latencyMs, providerCredentialId,
                    "UPSTREAM", attemptId, "ESTIMATED"), identity), reservation));   // V48: an estimate, and labelled as one
        } catch (UsageJournal.JournalUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Unsettled-usage recording failed (non-fatal): {}", e.getMessage());
        }
    }

    public void recordFailure(IdentityBundle bundle, String model, int status, String errorType,
                              Long latencyMs, String traceId) {
        recordFailure(bundle, model, status, errorType, latencyMs, traceId, RequestIdentity.NONE);
    }

    /** The same write, carrying the client request's identity (V52). */
    public void recordFailure(IdentityBundle bundle, String model, int status, String errorType,
                              Long latencyMs, String traceId, RequestIdentity identity) {
        recordFailure(bundle, model, null, status, errorType, latencyMs, traceId, identity);
    }

    /**
     * N5: the same write, naming the deployment a send LAST went to ({@code provider}; null when no send was
     * dispatched - a refusal, a budget gate). A failure row carries no tokens and no spend, so this names where the
     * request failed, never an invented send; every attempt and its provider is in {@code provider_dispatches}.
     */
    public void recordFailure(IdentityBundle bundle, String model, String provider, int status, String errorType,
                              Long latencyMs, String traceId, RequestIdentity identity) {
        if (bundle == null) {
            return;
        }
        try {
            persist(stamped(new UsageEvent(
                    bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                    model, provider,
                    0, 0, 0, BigDecimal.ZERO, false, traceId,
                    status, errorType, latencyMs, null,
                    "UPSTREAM", null, "UNKNOWN"), identity));   // V48: nothing is known about what a failure billed
        } catch (UsageJournal.JournalUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failure recording failed (non-fatal): {}", e.getMessage());
        }
    }

    /**
     * N5 (17 Oct 2026): read ONLY by the pre-settlement-value {@link #recordNewPath} shape, which no production path
     * calls any more. Every settlement, request intent, unsettled and failure row names the deployment the router
     * dispatched to (carried on the value or the capture); the registry's owner of a model is not the provider that
     * served it when one model sits behind two providers.
     *
     * <p>The provider that owns this model, from the REGISTRY SNAPSHOT — the same source of truth
     * routing reads (an immutable in-memory value; safe and cheap on the async thread). The model
     * arriving here is the SERVED id from the response body, so a live registry model resolves
     * directly; {@code "unknown"} remains only for the honest rare case — a model the snapshot
     * genuinely doesn't know (deleted between serve and this async record, or a foreign id an
     * upstream echoed). This replaced the last surviving legacy code-adapter prefix scan
     * ({@code supports()}), which reported "unknown" for every registry-only provider's model.
     */
    private String providerName(String model) {
        RegistrySnapshot.ModelEntry entry = registry.snapshot().models().get(model);
        return entry != null ? entry.provider() : "unknown";
    }
}
