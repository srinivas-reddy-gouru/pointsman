package io.illg.gateway.ratelimit;

import io.illg.gateway.core.limit.LimitAction;
import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.limit.LimitWindow;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.shadow.ScopePathShadow;
import io.illg.gateway.core.store.Derivation;
import io.illg.gateway.core.store.LimitRuleSnapshot;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import io.illg.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The counting pins, against real Redis with the REAL strategy on both sides: the rule counters
 * and the column counters, driven through the same lifecycle at the same instants, hold the SAME
 * used values - the property admission will rest on. And NOTHING REFUSES: a rule counter driven
 * past its budget throws nothing and blocks nothing.
 */
class LimitCountingShadowTest extends AbstractRedisStrategyTest {

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();
    private final UUID keyId = UUID.randomUUID();

    private RateLimitProperties props;
    private RateLimitStrategyRegistry registry;
    private LimitRuleSnapshot snapshot;
    private SimpleMeterRegistry meters;
    private LimitCountingShadow shadow;
    private RpmDimension rpm;
    private TpmDimension tpm;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // frozen: no refill during the test
        props.setTpmWindowMillis(86_400_000);
        registry = new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(executor)), "token-bucket");
        snapshot = mock(LimitRuleSnapshot.class);
        meters = new SimpleMeterRegistry();

        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(registry);
        ObjectProvider<io.illg.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);

        shadow = new LimitCountingShadow(snapshot, props, registryProvider, executorProvider, meters);
        rpm = new RpmDimension(new RateLimiter(), registry, props);
        tpm = new TpmDimension(new RateLimiter(), registry, props);
    }

    private IdentityBundle bundle(int rpmLimit, int tpmLimit) {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, new Limits(rpmLimit, tpmLimit, null, null), List.of());
    }

    private LimitRule orgRule(String kind, LimitAmount amount, String budget) {
        return new LimitRule(Derivation.limitRuleId("org", kind, orgId), orgScope,
                Map.of(), List.of(), amount, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private long used(String bucketKeyScope, long capacity) {
        String stored = (String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(bucketKeyScope,
                        CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED)), "tokens");
        return capacity - (long) Double.parseDouble(stored);
    }

    private double outcome(String outcome) {
        var c = meters.find(LimitCountingShadow.COUNTER).tag("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("after a sequence of requests, rule and column counters hold the SAME used values - requests and tokens both")
    void ruleAndColumnCountersAgreeAcrossTheLifecycle() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100"),
                orgRule("tpm", LimitAmount.TOKENS, "10000")));
        IdentityBundle bundle = bundle(100, 10_000);

        for (int i = 0; i < 3; i++) {
            // the rule side and the column side, same lifecycle, same instants
            LimitCountingShadow.Count count = shadow.attempt(bundle, orgPath);
            rpm.acquire(bundle);
            count.reserveTokens(500);
            TpmReservation res = tpm.reserve(bundle, 500);
            res.reconcile(700);                      // the truth is LARGER than the estimate
            count.reconcileAndCompare(700);
        }

        long ruleRpmUsed = used(LimitCountingShadow.KEY_PREFIX
                + Derivation.limitRuleId("org", "rpm", orgId), 100);
        long columnRpmUsed = used("rpm:org=" + orgId, 100);
        assertThat(ruleRpmUsed).as("requests: 3 attempts on both").isEqualTo(3).isEqualTo(columnRpmUsed);

        long ruleTpmUsed = used(LimitCountingShadow.KEY_PREFIX
                + Derivation.limitRuleId("org", "tpm", orgId), 10_000);
        long columnTpmUsed = used("tpm:org=" + orgId, 10_000);
        assertThat(ruleTpmUsed)
                .as("tokens: 3 x 700 AFTER reconciliation - the reserved 500 replaced by the "
                        + "larger truth on BOTH sides")
                .isEqualTo(2_100).isEqualTo(columnTpmUsed);

        assertThat(outcome("agree")).as("every comparison agreed").isEqualTo(3);
        assertThat(outcome("diverge")).isZero();
    }

    @Test
    @DisplayName("NOTHING REFUSES: a rule counter driven past its budget throws nothing, and the divergence is counted")
    void overBudgetRuleCounterRefusesNothing() {
        // a rule TIGHTER than the column: the column admits, the rule bucket floors
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "2")));
        IdentityBundle bundle = bundle(100, 10_000);

        assertThatCode(() -> {
            for (int i = 0; i < 5; i++) {
                LimitCountingShadow.Count count = shadow.attempt(bundle, orgPath);
                rpm.acquire(bundle);
                count.reconcileAndCompare(0);
            }
        }).as("five attempts against a budget of two: counted, floored, never refused")
                .doesNotThrowAnyException();

        assertThat(used("rpm:org=" + orgId, 100)).as("the column admitted all five").isEqualTo(5);
        assertThat(outcome("diverge"))
                .as("the floored rule bucket honestly reads as divergence, not silence")
                .isGreaterThan(0);
    }

    @Test
    @DisplayName("the namespaces are disjoint by prefix - no rule key can collide with a column key")
    void namespacesAreDisjoint() {
        String ruleBucket = TokenBucketStrategy.bucketKey(new CounterKey(
                LimitCountingShadow.KEY_PREFIX + Derivation.limitRuleId("org", "rpm", orgId),
                CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED));
        String columnBucket = TokenBucketStrategy.bucketKey(new CounterKey(
                "rpm:org=" + orgId, CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED));
        assertThat(ruleBucket).contains(LimitCountingShadow.KEY_PREFIX);
        assertThat(columnBucket).doesNotContain(LimitCountingShadow.KEY_PREFIX);
    }

    @Test
    @DisplayName("cost, measured: one full rule-side cycle against local Redis (printed, not asserted)")
    void costMeasured() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "1000000"),
                orgRule("tpm", LimitAmount.TOKENS, "100000000")));
        IdentityBundle bundle = bundle(1_000_000, 100_000_000);

        int iterations = 200;
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            LimitCountingShadow.Count count = shadow.attempt(bundle, orgPath);
            count.reserveTokens(500);
            count.reconcileAndCompare(700);
        }
        long perOpMicros = (System.nanoTime() - start) / iterations / 1_000;
        System.out.println("[limit-counts cost] full rule-side cycle (attempt + reserve + "
                + "reconcile + compare, 2 counters): ~" + perOpMicros + " us per request");
        assertThat(perOpMicros).as("sanity ceiling only - not a benchmark").isLessThan(50_000);
    }
}
