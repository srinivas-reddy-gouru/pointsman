package io.illg.gateway.tenancy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link ModelBudgetChecker} — the non-throwing per-model budget check used by routing. */
class ModelBudgetCheckerTest {

    private final SpendCounter spendCounter = mock(SpendCounter.class);

    private ModelBudgetChecker checker(Map<String, BudgetProperties.Budget> models) {
        return new ModelBudgetChecker(spendCounter, new BudgetProperties(null, models));
    }

    private static BudgetProperties.Budget budget(String amount) {
        return new BudgetProperties.Budget(new BigDecimal(amount), BudgetReset.MONTHLY);
    }

    @Test
    void anyModelBudgetsConfiguredReflectsConfig() {
        assertThat(checker(Map.of()).anyModelBudgetsConfigured()).isFalse();
        assertThat(checker(Map.of("gpt-5.5", budget("50"))).anyModelBudgetsConfigured()).isTrue();
    }

    @Test
    void modelWithNoBudgetIsAlwaysWithin() {
        assertThat(checker(Map.of("gpt-5.5", budget("50"))).isWithinBudget("gpt-4o-mini")).isTrue();
        verify(spendCounter, never()).spent(any());   // no lookup for an unbudgeted model
    }

    @Test
    void underBudgetIsWithin() {
        when(spendCounter.spent(any())).thenReturn(new BigDecimal("30"));
        assertThat(checker(Map.of("gpt-5.5", budget("50"))).isWithinBudget("gpt-5.5")).isTrue();
    }

    @Test
    void atOrOverBudgetIsNotWithin() {
        when(spendCounter.spent(any())).thenReturn(new BigDecimal("50"));
        assertThat(checker(Map.of("gpt-5.5", budget("50"))).isWithinBudget("gpt-5.5")).isFalse();
    }
}
