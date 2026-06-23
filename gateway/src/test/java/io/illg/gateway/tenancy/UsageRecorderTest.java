package io.illg.gateway.tenancy;

import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.routing.LlmProvider;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Unit tests for {@link UsageRecorder} (invoked directly, so it runs synchronously). */
class UsageRecorderTest {

    private final UsageEventRepository repo = mock(UsageEventRepository.class);
    private final TokenRateLimiter tpmLimiter = mock(TokenRateLimiter.class);
    private final SpendCounter spendCounter = mock(SpendCounter.class);
    private final BudgetProperties budgets = new BudgetProperties(null, Map.of());
    private final PricingProperties pricing = new PricingProperties(Map.of(
            "gpt-4o-mini", new PricingProperties.ModelRate(
                    new BigDecimal("0.00015"), new BigDecimal("0.0006"))));

    private final UUID tenantId = UUID.randomUUID();
    private final UUID keyId = UUID.randomUUID();

    private VirtualKeyPrincipal key(Integer rateLimitTpm) {
        return new VirtualKeyPrincipal(tenantId.toString(), keyId, "ab12cd34",
                List.of(), null, BudgetReset.MONTHLY, null, rateLimitTpm);
    }

    private UsageRecorder recorder() {
        LlmProvider openai = mock(LlmProvider.class);
        lenient().when(openai.supports("gpt-4o-mini")).thenReturn(true);
        lenient().when(openai.name()).thenReturn("openai");
        return new UsageRecorder(repo, pricing, List.of(openai), tpmLimiter, spendCounter, budgets);
    }

    @Test
    void recordsTokensCostAndProviderForAuthenticatedRequest() {
        recorder().record(key(null), "gpt-4o-mini", new Usage(1000, 500, 1500), false);

        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        UsageEvent e = captor.getValue();
        assertThat(e.getTenantId()).isEqualTo(tenantId);
        assertThat(e.getVirtualKeyId()).isEqualTo(keyId);
        assertThat(e.getModel()).isEqualTo("gpt-4o-mini");
        assertThat(e.getProvider()).isEqualTo("openai");
        assertThat(e.getTotalTokens()).isEqualTo(1500);
        assertThat(e.getCostUsd()).isEqualByComparingTo("0.00045");
        assertThat(e.isCacheHit()).isFalse();
    }

    @Test
    void cacheHitCostsNothing() {
        recorder().record(key(null), "gpt-4o-mini", new Usage(1000, 500, 1500), true);

        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getCostUsd()).isEqualByComparingTo("0");
        assertThat(captor.getValue().isCacheHit()).isTrue();
    }

    @Test
    void anonymousRequestIsNotRecorded() {
        new UsageRecorder(repo, pricing, List.of(), tpmLimiter, spendCounter, budgets)
                .record(null, "gpt-4o-mini", new Usage(1, 1, 2), false);
        verify(repo, never()).save(any());
        verify(spendCounter, never()).record(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void advancesSpendCounterBeforeSavingAcrossAllFourScopes() {
        recorder().record(key(null), "gpt-4o-mini", new Usage(1000, 500, 1500), false);

        // The increment MUST precede the save: a counting backend seeds a cold key from the ledger
        // SUM, so if the row were already persisted the seed would include this event and double-count.
        InOrder order = inOrder(spendCounter, repo);
        ArgumentCaptor<Collection<SpendScope>> scopes = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<BigDecimal> cost = ArgumentCaptor.forClass(BigDecimal.class);
        order.verify(spendCounter).record(scopes.capture(), cost.capture());
        order.verify(repo).save(any());

        assertThat(cost.getValue()).isEqualByComparingTo("0.00045");
        assertThat(scopes.getValue())
                .extracting(SpendScope::dimension)
                .containsExactlyInAnyOrder(SpendScope.Dimension.KEY, SpendScope.Dimension.TENANT,
                        SpendScope.Dimension.MODEL, SpendScope.Dimension.INSTANCE);
    }

    @Test
    void feedsTokenLimiterWhenTpmConfigured() {
        recorder().record(key(1000), "gpt-4o-mini", new Usage(1000, 500, 1500), false);
        verify(tpmLimiter).record(eq(keyId), eq(1500L));
    }

    @Test
    void doesNotFeedTokenLimiterWithoutTpmLimit() {
        recorder().record(key(null), "gpt-4o-mini", new Usage(1000, 500, 1500), false);
        verify(tpmLimiter, never()).record(any(), anyLong());
    }

    @Test
    void doesNotFeedTokenLimiterOnCacheHit() {
        recorder().record(key(1000), "gpt-4o-mini", new Usage(1000, 500, 1500), true);
        verify(tpmLimiter, never()).record(any(), anyLong());   // a hit consumed no provider tokens
    }
}
