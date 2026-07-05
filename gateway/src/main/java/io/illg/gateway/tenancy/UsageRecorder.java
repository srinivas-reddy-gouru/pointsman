package io.illg.gateway.tenancy;

import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.routing.LlmProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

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
    private final List<LlmProvider> providers;

    public UsageRecorder(UsageEventRepository usageEvents, List<LlmProvider> providers) {
        this.usageEvents = usageEvents;
        this.providers = providers;
    }

    /** Pre-tracing signature (tests, callers without a trace) — records with no trace correlation. */
    @Async
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost, boolean cacheHit) {
        recordNewPath(bundle, model, usage, cost, cacheHit, null);
    }

    /**
     * {@code traceId} is the request's trace (null when tracing is off), computed by the caller on
     * the request thread — this method runs {@link Async @Async} where no trace context exists.
     * "Store nothing but correlate everything": the spend row deep-links to its trace in whatever
     * backend the operator runs.
     */
    @Async
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost,
                              boolean cacheHit, String traceId) {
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
                    prompt, completion, total, spend, cacheHit, traceId));
        } catch (Exception e) {
            log.warn("Usage recording failed (non-fatal): {}", e.getMessage());
        }
    }

    /** The provider that owns this model, by asking the registered adapters (reuses routing logic). */
    private String providerName(String model) {
        return providers.stream()
                .filter(p -> p.supports(model))
                .map(LlmProvider::name)
                .findFirst()
                .orElse("unknown");
    }
}
