package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** One pricing function for the bound provider attempt and its later ledger settlement. */
public final class UsageCosts {
    private UsageCosts() { }
    public static BigDecimal cost(RegistrySnapshot prices, String model, Usage usage, BigDecimal fallback) {
        if (usage == null) return BigDecimal.ZERO;
        if (prices != null && model != null && prices.isPriced(model)) {
            if (usage.uncachedPromptTokens() != null) {
                return prices.cost(model, usage.uncachedPromptTokens(),
                        usage.cacheReadTokens() == null ? 0 : usage.cacheReadTokens(),
                        usage.cacheWriteTokens() == null ? 0 : usage.cacheWriteTokens(), usage.completionTokens());
            }
            return prices.cost(model, usage.promptTokens(), usage.completionTokens());
        }
        long tokens = (long) usage.promptTokens() + usage.completionTokens();
        return fallback == null || fallback.signum() == 0 || tokens <= 0 ? BigDecimal.ZERO
                : fallback.multiply(BigDecimal.valueOf(tokens)).divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
    }
}
