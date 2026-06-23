package io.illg.gateway.tenancy;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Operator-configured budgets that are <b>not</b> tied to an identity — so they work even with auth
 * disabled (no keys). They let a self-host user plan spend across LLMs without ever issuing a key:
 *
 * <pre>
 * illg:
 *   budgets:
 *     instance: { amount-usd: 200, reset: MONTHLY }   # whole-gateway cap
 *     models:
 *       gpt-5.5:  { amount-usd: 50,  reset: MONTHLY }
 *       opus-4.8: { amount-usd: 100 }                 # reset defaults to MONTHLY
 * </pre>
 *
 * <p>These compose with the identity-scoped budgets (per-key / tenant) via the same all-apply rule —
 * a request must be under every budget that applies. Both are enforced by {@link KeyLimitEnforcer};
 * the instance and per-model checks run for <em>every</em> request, the per-key/tenant checks only
 * when a key authenticated it.
 */
@ConfigurationProperties(prefix = "illg.budgets")
public record BudgetProperties(Budget instance, Map<String, Budget> models) {

    public BudgetProperties {
        if (models == null) {
            models = Map.of();
        }
    }

    /** A cap amount plus how often its window resets. */
    public record Budget(BigDecimal amountUsd, BudgetReset reset) {
        /** The reset cadence, defaulting to {@link BudgetReset#MONTHLY} when unset. */
        public BudgetReset resetOrDefault() {
            return reset == null ? BudgetReset.MONTHLY : reset;
        }
    }

    /** The configured budget for a model, or {@code null} if none. */
    public Budget forModel(String model) {
        return model == null ? null : models.get(model);
    }
}
