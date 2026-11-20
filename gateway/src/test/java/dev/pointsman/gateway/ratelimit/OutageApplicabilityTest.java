package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.CalendarAnchor;
import dev.pointsman.gateway.core.limit.LimitAction;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.LimitWindow;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the budget gate decides on when the counter store fails (review of the 15 September stores smoke): the engine
 * resolves every applicable counter from the in-memory rule snapshot BEFORE it touches the store, so a store failure
 * leaves it knowing which enforcing spend caps apply - and a resolution failure leaves it knowing that it does not know.
 * No Redis and no database: the store is a mock that throws.
 */
class OutageApplicabilityTest {

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();
    private final LimitRuleSnapshot snapshot = mock(LimitRuleSnapshot.class);
    private final RateLimitProperties props = new RateLimitProperties();

    @SuppressWarnings("unchecked")
    private LimitRuleEngine engineWithTheStoreDown() {
        // Loading a Lua script touches no Redis (TokenBucketStrategy loads its script in its constructor), so it runs for
        // real; every call that would reach the store throws, as an unreachable counter store does.
        dev.pointsman.gateway.redis.RedisScriptExecutor broken =
                mock(dev.pointsman.gateway.redis.RedisScriptExecutor.class, inv -> {
                    if (inv.getMethod().getName().endsWith("Script")) {
                        return inv.callRealMethod();
                    }
                    throw new RuntimeException("counter store unreachable");
                });
        RateLimitStrategyRegistry registry = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(broken, Clock.systemUTC())), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(registry);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(broken);
        return new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                new SimpleMeterRegistry(), Clock.systemUTC(), new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                        new RateLimitProperties()), new InMemoryBudgetTrustStore());
    }

    private IdentityBundle bundle() {
        return TestBundles.bundle(UUID.randomUUID(), true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private LimitRule monthlyCost(String name, LimitAction action) {
        return new LimitRule(UUID.nameUUIDFromBytes((name + orgId).getBytes()), orgScope, Map.of(),
                List.of(LimitAttribute.SCOPE), LimitAmount.COST, new BigDecimal("100"),
                new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
                        new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, 1)),
                action, LimitAttribute.SCOPE, null);
    }

    @Test
    void aStoreErrorAfterResolutionStillReportsTheEnforcingCostCaps() {
        LimitRule requests = new LimitRule(UUID.nameUUIDFromBytes(("rpm" + orgId).getBytes()), orgScope, Map.of(),
                List.of(LimitAttribute.SCOPE), LimitAmount.REQUESTS, new BigDecimal("1000"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                monthlyCost("block", LimitAction.BLOCK), monthlyCost("warn", LimitAction.WARN), requests));

        LimitRuleEngine.Count count = engineWithTheStoreDown()
                .attempt(bundle(), orgPath, 100, new BigDecimal("0.01"), null);

        assertThat(count.storeErrored()).as("the store failed after resolution").isTrue();
        assertThat(count.enforcingCostCaps())
                .as("the blocking spend cap applies; the warn cap never gates and the rpm rule is not money")
                .isEqualTo(1);
    }

    @Test
    void aResolutionThatFailsLeavesApplicabilityUnknown() {
        when(snapshot.rulesAt(any())).thenThrow(new IllegalStateException("rule snapshot unreadable"));

        LimitRuleEngine.Count count = engineWithTheStoreDown()
                .attempt(bundle(), orgPath, 100, new BigDecimal("0.01"), null);

        assertThat(count.storeErrored()).isTrue();
        assertThat(count.enforcingCostCaps())
                .as("nothing proves that no spend cap applies, so the gate must fail closed")
                .isEqualTo(-1);
    }
}
