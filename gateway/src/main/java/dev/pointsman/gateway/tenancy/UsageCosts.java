package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** One pricing function for the bound provider attempt and its later ledger settlement. */
public final class UsageCosts {
    private UsageCosts() { }
    /**
     * Why {@code u} cannot price a COST OBSERVATION, or null when it can (AO-R1, trust completion, 20 Oct 2026: the
     * one rule every learner applies - the policy-service reward through {@code RewardReporter.usageProblem} and the
     * in-process cost sampler through {@code QualityCostSelector}): none reported ({@code no_usage}); an untrusted
     * provider report, i.e. the gateway's conservative booking of numbers that did not add up or of an unaccepted
     * serving identity ({@code invalid_usage}); a gateway estimate, which is not a provider's bill
     * ({@code estimated_usage}); or counts that are negative or whose cache breakdown does not add up to the prompt
     * ({@code invalid_usage}). A charge can be booked from any of these; a cost can be LEARNED from none of them.
     */
    public static String costEvidenceProblem(Usage u) {
        if (u == null) {
            return "no_usage";
        }
        if (u.untrusted()) {
            // Native usage trust (20 Oct 2026): the provider reported usage that does not add up; its counts are the
            // gateway's conservative booking. A charge, never a measured cost: no cost and no token counts reach the
            // learner, whichever path (cache replay, coalesced delivery, late completion) carries it here. The learner's
            // closed vocabulary (policy-service schemas.py, unchanged) already has the reason: invalid_usage.
            return "invalid_usage";
        }
        if (Boolean.TRUE.equals(u.estimated())) {
            return "estimated_usage";
        }
        Integer uncached = u.uncachedPromptTokens();
        Integer read = u.cacheReadTokens();
        Integer write = u.cacheWriteTokens();
        if (u.promptTokens() < 0 || u.completionTokens() < 0 || (uncached != null && uncached < 0)
                || (read != null && read < 0) || (write != null && write < 0)) {
            return "invalid_usage";
        }
        if (uncached != null && (long) uncached + (read == null ? 0 : read) + (write == null ? 0 : write)
                != u.promptTokens()) {
            return "invalid_usage";
        }
        return null;
    }

    /**
     * The money one usage settles at: the cache-aware price at {@code prices} (the attempt's pinned snapshot), or the
     * fallback per-1k rate for an unpriced model. For an UNTRUSTED booking that carries the attempt's admitted money
     * ({@link Usage#bookingFloorUsd}, AO-R2) the result is never below that floor; every other usage settles exactly at
     * its price (a trusted discount refunds, a trusted overrun charges more).
     */
    public static BigDecimal cost(RegistrySnapshot prices, String model, Usage usage, BigDecimal fallback) {
        if (usage == null) return BigDecimal.ZERO;
        BigDecimal priced = priced(prices, model, usage, fallback);
        BigDecimal floor = usage.untrusted() ? usage.bookingFloorUsd() : null;
        return floor != null && floor.compareTo(priced) > 0 ? floor : priced;
    }

    private static BigDecimal priced(RegistrySnapshot prices, String model, Usage usage, BigDecimal fallback) {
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
