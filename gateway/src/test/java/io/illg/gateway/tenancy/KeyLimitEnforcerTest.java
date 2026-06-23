package io.illg.gateway.tenancy;

import io.illg.gateway.exception.BudgetExceededException;
import io.illg.gateway.exception.KeyRateLimitException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link KeyLimitEnforcer} — rate limits, per-key / tenant / instance / per-model budgets. */
class KeyLimitEnforcerTest {

    private static final String MODEL = "gpt-4o-mini";
    private static final BudgetProperties NO_GLOBAL_BUDGETS = new BudgetProperties(null, Map.of());

    private final SpendCounter spendCounter = mock(SpendCounter.class);
    private final TenantRepository tenants = mock(TenantRepository.class);
    private final RpmRateLimiter rpmLimiter = mock(RpmRateLimiter.class);
    private final TokenRateLimiter tpmLimiter = mock(TokenRateLimiter.class);

    private KeyLimitEnforcer enforcer(BudgetProperties budgets) {
        return new KeyLimitEnforcer(spendCounter, tenants, rpmLimiter, tpmLimiter, budgets, 30);
    }

    private final KeyLimitEnforcer enforcer = enforcer(NO_GLOBAL_BUDGETS);

    KeyLimitEnforcerTest() {
        lenient().when(tenants.findById(any())).thenReturn(Optional.empty());
    }

    private VirtualKeyPrincipal key(BigDecimal budget, BudgetReset reset, Integer rpm, Integer tpm) {
        return new VirtualKeyPrincipal(UUID.randomUUID().toString(), UUID.randomUUID(), "ab12cd34",
                List.of(), budget, reset == null ? BudgetReset.MONTHLY : reset, rpm, tpm);
    }

    private static BudgetProperties.Budget budget(String amount) {
        return new BudgetProperties.Budget(new BigDecimal(amount), BudgetReset.MONTHLY);
    }

    // ── per-key limits ────────────────────────────────────────────────────────────

    @Test
    void anonymousRequestIsAllowedWhenNoGlobalBudgets() {
        assertThatCode(() -> enforcer.enforce(null, MODEL)).doesNotThrowAnyException();
        verify(rpmLimiter, never()).tryAcquire(any(), anyInt());
    }

    @Test
    void passesWhenUnderAllLimits() {
        when(rpmLimiter.tryAcquire(any(), eq(10))).thenReturn(true);
        when(spendCounter.spent(any())).thenReturn(new BigDecimal("2.00"));

        assertThatCode(() -> enforcer.enforce(key(new BigDecimal("10.00"), BudgetReset.MONTHLY, 10, null), MODEL))
                .doesNotThrowAnyException();
    }

    @Test
    void throws429WhenRequestRateExceeded() {
        when(rpmLimiter.tryAcquire(any(), eq(5))).thenReturn(false);
        assertThatThrownBy(() -> enforcer.enforce(key(new BigDecimal("10.00"), null, 5, null), MODEL))
                .isInstanceOf(KeyRateLimitException.class);
    }

    @Test
    void throws429WhenTokenRateExceeded() {
        when(tpmLimiter.withinLimit(any(), eq(1000))).thenReturn(false);
        assertThatThrownBy(() -> enforcer.enforce(key(null, null, null, 1000), MODEL))
                .isInstanceOf(KeyRateLimitException.class);
    }

    @Test
    void throws402WhenKeyBudgetReached() {
        when(spendCounter.spent(any())).thenReturn(new BigDecimal("10.00"));
        assertThatThrownBy(() -> enforcer.enforce(key(new BigDecimal("10.00"), null, null, null), MODEL))
                .isInstanceOf(BudgetExceededException.class);
    }

    @Test
    void throws402WhenTenantBudgetReached() {
        VirtualKeyPrincipal k = key(null, null, null, null);
        when(tenants.findById(UUID.fromString(k.tenantId())))
                .thenReturn(Optional.of(new Tenant("Capped", new BigDecimal("10.00"))));
        when(spendCounter.spent(any())).thenReturn(new BigDecimal("10.00"));

        assertThatThrownBy(() -> enforcer.enforce(k, MODEL)).isInstanceOf(BudgetExceededException.class);
    }

    @Test
    void noLimitsConfiguredAlwaysPasses() {
        assertThatCode(() -> enforcer.enforce(key(null, null, null, null), MODEL)).doesNotThrowAnyException();
        verify(spendCounter, never()).spent(any());
    }

    // ── identity-free budgets (work without auth) ─────────────────────────────────

    @Test
    void throws402WhenInstanceBudgetReached() {
        BudgetProperties b = new BudgetProperties(budget("10"), Map.of());
        when(spendCounter.spent(any())).thenReturn(new BigDecimal("10"));

        assertThatThrownBy(() -> enforcer(b).enforce(key(null, null, null, null), MODEL))
                .isInstanceOf(BudgetExceededException.class);
    }

    @Test
    void perModelBudgetAppliesEvenToAnonymousRequests() {
        BudgetProperties b = new BudgetProperties(null, Map.of("gpt-5.5", budget("5")));
        when(spendCounter.spent(any())).thenReturn(new BigDecimal("5"));

        assertThatThrownBy(() -> enforcer(b).enforce(null, "gpt-5.5"))
                .isInstanceOf(BudgetExceededException.class);
    }

    @Test
    void perModelBudgetDoesNotAffectOtherModels() {
        BudgetProperties b = new BudgetProperties(null, Map.of("gpt-5.5", budget("5")));
        assertThatCode(() -> enforcer(b).enforce(null, "gpt-4o-mini")).doesNotThrowAnyException();
        verify(spendCounter, never()).spent(any());   // no budget for this model → no spend lookup
    }

    // ── window math ───────────────────────────────────────────────────────────────

    @Test
    void windowStartHonoursResetCadence() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        assertThat(KeyLimitEnforcer.windowStart(BudgetReset.DAILY))
                .isEqualTo(today.atStartOfDay().toInstant(ZoneOffset.UTC));
        assertThat(KeyLimitEnforcer.windowStart(BudgetReset.MONTHLY))
                .isEqualTo(today.withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC));
        assertThat(KeyLimitEnforcer.windowStart(BudgetReset.WEEKLY))
                .isEqualTo(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        .atStartOfDay().toInstant(ZoneOffset.UTC));
    }
}
