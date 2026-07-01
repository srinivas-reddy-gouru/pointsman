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
import java.util.UUID;

import static io.illg.gateway.tenancy.KeyLimitEnforcer.windowStart;

/**
 * Writes one {@link UsageEvent} per billable data-plane request — the append-only stream that
 * budgets, the dashboard, and per-arm reward roll up from.
 *
 * <p>Recording is {@link Async asynchronous} and fail-safe: it runs off the request hot path and a
 * failure is logged but never propagated, so accounting can never break a user's request. Anonymous
 * requests (no virtual key) are not recorded — there is no key/tenant to attribute them to. A
 * cache-hit request records zero cost (no provider spend) but is still logged for analytics.
 */
@Service
public class UsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(UsageRecorder.class);

    private final UsageEventRepository usageEvents;
    private final PricingProperties pricing;
    private final List<LlmProvider> providers;
    private final TokenRateLimiter tpmLimiter;
    private final SpendCounter spendCounter;
    private final BudgetProperties budgets;

    public UsageRecorder(UsageEventRepository usageEvents, PricingProperties pricing,
                         List<LlmProvider> providers, TokenRateLimiter tpmLimiter,
                         SpendCounter spendCounter, BudgetProperties budgets) {
        this.usageEvents = usageEvents;
        this.pricing = pricing;
        this.providers = providers;
        this.tpmLimiter = tpmLimiter;
        this.spendCounter = spendCounter;
        this.budgets = budgets;
    }

    @Async
    public void record(VirtualKeyPrincipal key, String model, Usage usage, boolean cacheHit) {
        if (key == null) {
            return;   // anonymous request — nothing to attribute
        }
        try {
            int prompt = usage != null ? usage.promptTokens() : 0;
            int completion = usage != null ? usage.completionTokens() : 0;
            int total = usage != null ? usage.totalTokens() : prompt + completion;
            // A cache hit incurred no provider spend, so it draws down no budget.
            BigDecimal cost = cacheHit ? BigDecimal.ZERO : pricing.cost(model, prompt, completion);

            // Advance the live spend counter BEFORE persisting the row. A counting backend seeds a cold
            // key from the ledger SUM; if the row were already saved, the seed would include this event
            // and the increment would double-count it. (No-op for the ledger-direct backend.)
            spendCounter.record(spendScopes(key, model), cost);

            usageEvents.save(new UsageEvent(
                    UUID.fromString(key.tenantId()), key.keyId(),
                    model, providerName(model),
                    prompt, completion, total, cost, cacheHit));

            // Feed the tokens-per-minute window (only when the key has a TPM limit, and never for a
            // cache hit — a hit consumed no provider tokens, just as it incurred no cost).
            if (key.rateLimitTpm() != null && !cacheHit) {
                tpmLimiter.record(key.keyId(), total);
            }
        } catch (Exception e) {
            log.warn("Usage recording failed for key {} (non-fatal): {}", key.keyPrefix(), e.getMessage());
        }
    }

    /**
     * New identity-path usage write: persists the {@link UsageEvent} scoped by the bundle's
     * org/app/user/key chain — the durable ledger the fail-closed {@code LedgerBudgetOracle} sums. It does
     * <b>not</b> touch the legacy {@code SpendCounter}/{@code TokenRateLimiter} (the new path's live
     * counting is the Redis engine); it only writes the row. {@code cost} is the <b>same</b> value the
     * Redis budget counter was charged (passed from the reconcile point), so the ledger and the live
     * counter agree. Async + fail-safe: a write failure is logged, never propagated — accounting can't
     * inflate response tail latency or break the request.
     */
    @Async
    public void recordNewPath(IdentityBundle bundle, String model, Usage usage, BigDecimal cost, boolean cacheHit) {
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
                    prompt, completion, total, spend, cacheHit));
        } catch (Exception e) {
            log.warn("New-path usage recording failed (non-fatal): {}", e.getMessage());
        }
    }

    /**
     * The spend dimensions this request draws down: its key, tenant, model, and the gateway instance.
     * Each window is computed identically to {@link KeyLimitEnforcer}'s read side — the key's own reset
     * cadence, the model/instance reset from config (monthly default), and the tenant always monthly —
     * so an increment lands on exactly the key a later budget check reads.
     */
    private List<SpendScope> spendScopes(VirtualKeyPrincipal key, String model) {
        BudgetProperties.Budget modelBudget = budgets.forModel(model);
        BudgetReset modelReset = modelBudget != null ? modelBudget.resetOrDefault() : BudgetReset.MONTHLY;
        BudgetProperties.Budget instance = budgets.instance();
        BudgetReset instanceReset = instance != null ? instance.resetOrDefault() : BudgetReset.MONTHLY;
        return List.of(
                SpendScope.key(key.keyId(), windowStart(key.budgetReset())),
                SpendScope.tenant(UUID.fromString(key.tenantId()), windowStart(BudgetReset.MONTHLY)),
                SpendScope.model(model, windowStart(modelReset)),
                SpendScope.instance(windowStart(instanceReset)));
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
