package io.illg.gateway.tenancy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.illg.gateway.exception.BudgetExceededException;
import io.illg.gateway.exception.KeyRateLimitException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.Optional;
import java.util.UUID;

/**
 * Enforces a virtual key's limits <em>before</em> a request is routed to a provider: the
 * requests-per-minute and tokens-per-minute rate limits, the per-key budget, and the tenant-wide
 * budget.
 *
 * <p>Everything is skipped for anonymous requests and for limits left unset ({@code null} = no
 * limit). Checks run cheapest-first — the in-memory rate limiters before the budget aggregate
 * queries — so a throttled key never reaches the database. Budgets are hierarchical: a request must
 * be under <em>both</em> its key budget and its tenant budget, and the per-key window honours the
 * key's {@link BudgetReset} (daily/weekly/monthly) while the tenant budget is monthly.
 *
 * <p>Because usage is recorded asynchronously, budgets and the token limiter are <em>eventual</em>
 * caps: a burst can overshoot slightly before the records land, after which further requests are
 * blocked. The tenant's configured budget is memoised for 30 s to keep this off the per-request
 * database path when it isn't changing.
 */
@Service
public class KeyLimitEnforcer {

    private final SpendCounter spendCounter;
    private final TenantRepository tenants;
    private final RpmRateLimiter rpmLimiter;
    private final TokenRateLimiter tpmLimiter;
    private final BudgetProperties budgets;
    private final Cache<UUID, Optional<BigDecimal>> tenantBudgetCache;

    public KeyLimitEnforcer(SpendCounter spendCounter, TenantRepository tenants,
                            RpmRateLimiter rpmLimiter, TokenRateLimiter tpmLimiter,
                            BudgetProperties budgets,
                            @Value("${illg.budgets.tenant-config-ttl-seconds:30}") long tenantConfigTtlSeconds) {
        this.spendCounter = spendCounter;
        this.tenants = tenants;
        this.rpmLimiter = rpmLimiter;
        this.tpmLimiter = tpmLimiter;
        this.budgets = budgets;
        // Caches the tenant's budget *config* lookup (findById), distinct from spend (the SpendCounter).
        // The TTL bounds how quickly an admin's change to a tenant budget takes effect.
        this.tenantBudgetCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, tenantConfigTtlSeconds)))
                .maximumSize(10_000)
                .build();
    }

    /**
     * Validates the request against every budget and limit that applies.
     *
     * <p>The <b>instance</b> and <b>per-model</b> budgets are identity-free, so they run for every
     * request — including anonymous ones with auth disabled. The per-key rate limits and the per-key /
     * tenant budgets run only when a key authenticated the request.
     *
     * @param key   the authenticated key, or {@code null} for an anonymous request
     * @param model the requested model (used for the per-model budget)
     * @throws KeyRateLimitException   (429) if the per-minute request or token rate is exceeded
     * @throws BudgetExceededException (402) if any applicable budget is reached
     */
    public void enforce(VirtualKeyPrincipal key, String model) {
        // Identity-free budgets first — these work whether or not the request is authenticated.
        enforceInstanceBudget();
        enforceModelBudget(model);

        if (key == null) {
            return;   // anonymous — no per-key limits to apply
        }
        UUID keyId = key.keyId();

        if (key.rateLimitRpm() != null && !rpmLimiter.tryAcquire(keyId, key.rateLimitRpm())) {
            throw KeyRateLimitException.requestsPerMinute(key.rateLimitRpm());
        }
        if (key.rateLimitTpm() != null && !tpmLimiter.withinLimit(keyId, key.rateLimitTpm())) {
            throw KeyRateLimitException.tokensPerMinute(key.rateLimitTpm());
        }

        if (key.budgetUsd() != null) {
            BigDecimal spent = spendCounter.spent(SpendScope.key(keyId, windowStart(key.budgetReset())));
            if (spent.compareTo(key.budgetUsd()) >= 0) {
                throw new BudgetExceededException(key.budgetUsd(), spent, "API key");
            }
        }

        UUID tenantId = UUID.fromString(key.tenantId());
        BigDecimal tenantBudget = tenantBudgetCache.get(tenantId, this::loadTenantBudget).orElse(null);
        if (tenantBudget != null) {
            BigDecimal spent = spendCounter.spent(SpendScope.tenant(tenantId, monthStartUtc()));
            if (spent.compareTo(tenantBudget) >= 0) {
                throw new BudgetExceededException(tenantBudget, spent, "tenant");
            }
        }
    }

    /** The whole-gateway spend cap (identity-free); enforced for every request when configured. */
    private void enforceInstanceBudget() {
        BudgetProperties.Budget instance = budgets.instance();
        if (instance == null || instance.amountUsd() == null) {
            return;
        }
        BigDecimal spent = spendCounter.spent(SpendScope.instance(windowStart(instance.resetOrDefault())));
        if (spent.compareTo(instance.amountUsd()) >= 0) {
            throw new BudgetExceededException(instance.amountUsd(), spent, "gateway instance");
        }
    }

    /**
     * The per-model spend cap (identity-free). For a concrete model this blocks (402); for a group
     * name there is no recorded spend under that name, so it is a no-op here — the candidate-level
     * budget-aware reroute (R3) handles groups.
     */
    private void enforceModelBudget(String model) {
        BudgetProperties.Budget modelBudget = budgets.forModel(model);
        if (modelBudget == null || modelBudget.amountUsd() == null) {
            return;
        }
        BigDecimal spent = spendCounter.spent(SpendScope.model(model, windowStart(modelBudget.resetOrDefault())));
        if (spent.compareTo(modelBudget.amountUsd()) >= 0) {
            throw new BudgetExceededException(modelBudget.amountUsd(), spent, "model '" + model + "'");
        }
    }

    private Optional<BigDecimal> loadTenantBudget(UUID tenantId) {
        return tenants.findById(tenantId).map(Tenant::getMonthlyBudgetUsd);
    }

    /** Start of the current budget window (UTC) for the given reset cadence. Package-private for testing. */
    static Instant windowStart(BudgetReset reset) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate start = switch (reset == null ? BudgetReset.MONTHLY : reset) {
            case DAILY   -> today;
            case WEEKLY  -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case MONTHLY -> today.withDayOfMonth(1);
        };
        return start.atStartOfDay().toInstant(ZoneOffset.UTC);
    }

    private static Instant monthStartUtc() {
        return YearMonth.now(ZoneOffset.UTC).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
    }
}
