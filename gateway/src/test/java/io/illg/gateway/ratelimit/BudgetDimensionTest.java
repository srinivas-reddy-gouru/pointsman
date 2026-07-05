package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link BudgetDimension}: the fixed-window reserve+reconcile happy path, the money→micros conversion, and
 * — the distinguishing behavior — <b>fail-CLOSED</b> via the ledger oracle on a store outage (vs the other
 * dimensions' fail-open).
 */
class BudgetDimensionTest extends AbstractRedisStrategyTest {

    private static final BudgetOracle LEDGER_UNDER = (b, m, c) -> true;    // ledger says under cap
    private static final BudgetOracle LEDGER_OVER = (b, m, c) -> false;    // ledger says over cap (or unavailable)

    @Test
    void reservesThenReconcilesSpendViaFixedWindow() {
        RateLimitProperties props = new RateLimitProperties();
        BudgetDimension budget = new BudgetDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new FixedWindowStrategy(executor)), "fixed-window"),
                props, LEDGER_UNDER);

        UUID keyId = UUID.randomUUID();
        IdentityBundle bundle = keyBudget(keyId, new BigDecimal("10.00"));   // key budget $10

        BudgetReservation reservation = budget.reserve(bundle, "gpt-4", "chat", new BigDecimal("0.50"));
        assertThat(reservation.allowed()).isTrue();
        assertThat(reservation.validatedViaLedger()).isFalse();             // normal Redis path

        reservation.reconcile(new BigDecimal("0.70"));                      // real cost $0.70

        // ONE counter per scope: the model/type slots are the SCOPE_TOTAL constant, never the request's
        // model or type — a per-model key would fragment the cap (cap × models × types) and diverge from
        // the ledger oracle, which sums the scope's total spend.
        long bucket = System.currentTimeMillis() / props.getBudgetWindowMillis();
        CounterKey unified = new CounterKey("budget:key=" + keyId, "-", "-");
        long spentMicros = Long.parseLong(raw.opsForValue().get(FixedWindowStrategy.windowKey(unified, bucket)));
        assertThat(spentMicros).isEqualTo(700_000);                        // $0.70, reconciled up from $0.50
        assertThat(raw.hasKey(FixedWindowStrategy.windowKey(
                new CounterKey("budget:key=" + keyId, "gpt-4", "chat"), bucket)))
                .as("no per-model budget fragment").isFalse();

        // A DIFFERENT model's spend lands on the SAME counter — the cap is cumulative across models.
        budget.reserve(bundle, "claude-3", "stream", new BigDecimal("0.30")).reconcile(new BigDecimal("0.30"));
        assertThat(Long.parseLong(raw.opsForValue().get(FixedWindowStrategy.windowKey(unified, bucket))))
                .isEqualTo(1_000_000);                                     // $0.70 + $0.30 on one counter

        // Confirm budget uses the BUDGET reset window, not the RPM minute: the rpm-minute bucket is absent.
        long rpmBucket = System.currentTimeMillis() / 60_000;
        assertThat(raw.hasKey(FixedWindowStrategy.windowKey(unified, rpmBucket))).isFalse();
    }

    @Test
    void deniesAtTheGlobalGatewayBudgetCap() {
        // The whole-gateway cap (the legacy "instance budget"): binds even for a key with NO caps of its
        // own — the global scope is the only budget scope emitted for it.
        RateLimitProperties props = new RateLimitProperties();
        props.setGlobalBudgetMicros(1_000_000L);   // $1.00 gateway-wide
        BudgetDimension budget = new BudgetDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new FixedWindowStrategy(executor)), "fixed-window"),
                props, LEDGER_UNDER);
        IdentityBundle uncapped = keyBudget(UUID.randomUUID(), null);

        BudgetReservation first = budget.reserve(uncapped, "gpt-4", "chat", new BigDecimal("0.60"));
        assertThat(first.allowed()).isTrue();                                  // $0.60 ≤ $1.00
        first.reconcile(new BigDecimal("0.60"));

        BudgetReservation second = budget.reserve(uncapped, "gpt-4", "chat", new BigDecimal("0.60"));
        assertThat(second.allowed()).isFalse();                                // $1.20 > $1.00 → deny
        assertThat(second.rejectedScope()).isEqualTo("global");
    }

    @Test
    void failsClosedAdmittingOnlyWhenTheLedgerSaysUnderBudget() {
        BudgetDimension underBudget = failClosedDimension(LEDGER_UNDER);
        BudgetReservation reservation = underBudget.reserve(
                keyBudget(UUID.randomUUID(), new BigDecimal("10.00")), "gpt-4", "chat", new BigDecimal("0.05"));

        assertThat(reservation.allowed()).isTrue();                        // Redis down, ledger under → admit
        assertThat(reservation.validatedViaLedger()).isTrue();
        // Ledger-path reservation has a null outcome → reconcile must be a guarded no-op, not an NPE.
        assertThatCode(() -> reservation.reconcile(new BigDecimal("0.05"))).doesNotThrowAnyException();
    }

    @Test
    void failsClosedDenyingWhenTheLedgerSaysOverBudget() {
        BudgetDimension overBudget = failClosedDimension(LEDGER_OVER);
        BudgetReservation reservation = overBudget.reserve(
                keyBudget(UUID.randomUUID(), new BigDecimal("10.00")), "gpt-4", "chat", new BigDecimal("0.05"));

        assertThat(reservation.allowed()).isFalse();                       // Redis down, ledger over → DENY
        assertThat(reservation.validatedViaLedger()).isTrue();
    }

    @Test
    void convertsMoneyToMicros() {
        assertThat(BudgetDimension.toMicros(new BigDecimal("0.05"))).isEqualTo(50_000);
        assertThat(BudgetDimension.toMicros(new BigDecimal("10.00"))).isEqualTo(10_000_000);
        assertThat(BudgetDimension.toMicros(new BigDecimal("1.234567"))).isEqualTo(1_234_567);
        assertThat(BudgetDimension.toMicros(new BigDecimal("100000.00"))).isEqualTo(100_000_000_000L);   // $100k fits in long
    }

    private BudgetDimension failClosedDimension(BudgetOracle oracle) {
        // A throwing strategy simulates the Redis budget counter being down → the fail-closed path runs.
        return new BudgetDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new ThrowingStrategy()), "throwing"),
                new RateLimitProperties(), oracle);
    }

    private static IdentityBundle keyBudget(UUID keyId, BigDecimal budget) {
        return io.illg.gateway.identity.TestBundles.bundle(keyId, true, null, null, null,
                new Limits(null, null, budget, null, null), Limits.NONE, Limits.NONE, Limits.NONE, Map.of(), List.of());
    }
}
