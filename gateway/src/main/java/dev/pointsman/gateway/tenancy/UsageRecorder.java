package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.identity.IdentityBundle;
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
 * <p>Recording is {@link Async asynchronous} and fail-safe: it runs off the request hot path and a
 * failure is logged but never propagated, so accounting can never break a user's request. {@code cost}
 * is the <b>same</b> value the Redis budget counter was charged (passed from the controller's reconcile
 * point, never recomputed), so the durable ledger and the live counter agree by construction. A cache
 * hit records zero cost (no provider spend) but is still logged for analytics.
 */
@Service
public class UsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(UsageRecorder.class);

    private final UsageEventRepository usageEvents;
    private final ModelRegistry registry;

    public UsageRecorder(UsageEventRepository usageEvents, ModelRegistry registry) {
        this.usageEvents = usageEvents;
        this.registry = registry;
    }

    /** Pre-tracing signature (tests, callers without a trace) — records with no trace correlation. */
    @Async
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost, boolean cacheHit) {
        recordNewPath(bundle, model, usage, cost, cacheHit, null, null);
    }

    /** Pre-Phase-A signature (existing tests/callers) — success row, no latency. */
    @Async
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
    @Async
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
    @Async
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
            usageEvents.save(new UsageEvent(
                    bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                    model, providerName(model),
                    prompt, completion, total, spend, cacheHit, traceId,
                    200, null, latencyMs, providerCredentialId));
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
    @Async
    public void recordFailure(IdentityBundle bundle, String model, int status, String errorType,
                              Long latencyMs, String traceId) {
        if (bundle == null) {
            return;
        }
        try {
            usageEvents.save(new UsageEvent(
                    bundle.orgId(), bundle.appId(), bundle.userId(), bundle.keyId(),
                    model, model == null ? null : providerName(model),
                    0, 0, 0, BigDecimal.ZERO, false, traceId,
                    status, errorType, latencyMs));
        } catch (Exception e) {
            log.warn("Failure recording failed (non-fatal): {}", e.getMessage());
        }
    }

    /**
     * The provider that owns this model, from the REGISTRY SNAPSHOT — the same source of truth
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
