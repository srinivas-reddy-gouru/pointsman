package io.illg.gateway.tenancy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link LedgerSpendCounter} — exact, direct ledger reads with no caching. */
class LedgerSpendCounterTest {

    private final UsageEventRepository usageEvents = mock(UsageEventRepository.class);
    private final LedgerSpendCounter counter = new LedgerSpendCounter(usageEvents);

    private static final Instant WINDOW = Instant.parse("2026-06-01T00:00:00Z");

    @Test
    void routesEachDimensionToTheRightLedgerQuery() {
        UUID keyId = UUID.randomUUID();
        UUID tenantId = UUID.randomUUID();
        when(usageEvents.sumCostByVirtualKeyIdSince(eq(keyId), eq(WINDOW))).thenReturn(new BigDecimal("1"));
        when(usageEvents.sumCostByTenantIdSince(eq(tenantId), eq(WINDOW))).thenReturn(new BigDecimal("2"));
        when(usageEvents.sumCostByModelSince(eq("gpt-4o-mini"), eq(WINDOW))).thenReturn(new BigDecimal("3"));
        when(usageEvents.sumCostSince(eq(WINDOW))).thenReturn(new BigDecimal("4"));

        assertThat(counter.spent(SpendScope.key(keyId, WINDOW))).isEqualByComparingTo("1");
        assertThat(counter.spent(SpendScope.tenant(tenantId, WINDOW))).isEqualByComparingTo("2");
        assertThat(counter.spent(SpendScope.model("gpt-4o-mini", WINDOW))).isEqualByComparingTo("3");
        assertThat(counter.spent(SpendScope.instance(WINDOW))).isEqualByComparingTo("4");
    }

    @Test
    void readsTheLedgerEveryCallNoCaching() {
        when(usageEvents.sumCostSince(any())).thenReturn(new BigDecimal("5"));

        counter.spent(SpendScope.instance(WINDOW));
        counter.spent(SpendScope.instance(WINDOW));

        verify(usageEvents, times(2)).sumCostSince(any());   // exact: no stale cached value
    }

    @Test
    void differentTenantsQueryIndependently() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        when(usageEvents.sumCostByTenantIdSince(eq(tenantA), any())).thenReturn(new BigDecimal("7"));
        when(usageEvents.sumCostByTenantIdSince(eq(tenantB), any())).thenReturn(new BigDecimal("8"));

        assertThat(counter.spent(SpendScope.tenant(tenantA, WINDOW))).isEqualByComparingTo("7");
        assertThat(counter.spent(SpendScope.tenant(tenantB, WINDOW))).isEqualByComparingTo("8");
    }
}
