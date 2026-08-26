package dev.pointsman.gateway.ratelimit;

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
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.Requirements;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * THE MODEL-KEYED RECHECK (the lying-control fix): a rule with applies_when model resolves NULL
 * at admission on group traffic - the strategy has not picked yet - so the gate rechecks AFTER
 * selection, per arm, with a real atomic reservation against exactly the counters admission
 * could not resolve. Reserve, not read: same single round trip, no check-then-act race, and the
 * release problem dissolves because a refusal writes nothing (the script is all-or-nothing) and
 * a dispatched attempt reconciles through the universal reconcile-at-exit lifecycle.
 *
 * <p>Targets are OFF by construction: a direct-model request's model-keyed rules matched and
 * reserved at admission - consulting the engine again would double-reserve.
 */
class ModelKeyedRuleGateTest extends AbstractRedisStrategyTest {

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();
    private final UUID keyId = UUID.randomUUID();

    private RateLimitProperties props;
    private LimitRuleSnapshot snapshot;
    private SimpleMeterRegistry meters;
    private RegistrySnapshot registry;

    @BeforeEach
    void setUp() {
        props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // frozen: no refill during the test
        props.setTpmWindowMillis(86_400_000);
        snapshot = mock(LimitRuleSnapshot.class);
        meters = new SimpleMeterRegistry();
        registry = mock(RegistrySnapshot.class);
        when(registry.isPriced("kimi-k2.6")).thenReturn(true);
        when(registry.cost("kimi-k2.6", 100, 50)).thenReturn(new BigDecimal("0.010000"));
    }

    @SuppressWarnings("unchecked")
    private LimitRuleEngine engine() {
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, java.time.Clock.systemUTC())), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);
        return new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, java.time.Clock.systemUTC(),
                new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                        new RateLimitProperties()));
    }

    private IdentityBundle bundle() {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private static Requirements textOnly() {
        return new Requirements(Set.of(), false, false, false, 100, null);
    }

    private RequestBudgetGate gate(LimitRuleEngine engine, boolean modelRules) {
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), meters,
                bundle(), textOnly(), registry, 100, 50, Optional.empty(),
                null, RuleCostVerdict.UNSPOKEN, false, null,
                engine, orgPath, modelRules);
    }

    /** His exact rule shape, capacity 1 so the second request crosses it. */
    private LimitRule modelRequestsRule(String budget, LimitAction action) {
        return new LimitRule(UUID.nameUUIDFromBytes(("model-rule" + orgId).getBytes()), orgScope,
                Map.of(LimitAttribute.MODEL, "kimi-k2.6"), List.of(LimitAttribute.SCOPE),
                LimitAmount.REQUESTS, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                action, LimitAttribute.SCOPE, null);
    }

    @Test
    @DisplayName("THE non-negotiable: a group arm over its model-keyed rule is refused at the gate")
    void aGroupArmOverItsModelKeyedRuleIsRefusedAtTheGate() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRequestsRule("1", LimitAction.BLOCK)));
        LimitRuleEngine engine = engine();

        // Admission's view of a group request: model NULL, so the rule cannot match - the
        // agreement half of the finding, asserted rather than assumed.
        LimitRuleEngine.Count admission = engine.attempt(bundle(), orgPath, 100, null, null);
        assertThat(admission.wouldRefuse()).isNull();
        assertThat(admission.rpmRemaining())
                .as("no gating counter spoke at admission - the rule was invisible there")
                .isEqualTo(Long.MAX_VALUE);

        RequestBudgetGate gate = gate(engine, true);
        BudgetGate.Attempt first = gate.reserve("kimi-k2.6");
        assertThat(first.modelLimit()).as("capacity 1: the first arm reservation fits").isNull();
        assertThat(first.allowed()).isTrue();

        BudgetGate.Attempt second = gate.reserve("kimi-k2.6");
        assertThat(second.modelLimit())
                .as("the finding: without the gate this arm serves and the operator's rule is a "
                        + "confirmed value nobody honours")
                .isNotNull();
        assertThat(second.modelLimit().constraint()).contains("rpm");
    }

    @Test
    @DisplayName("the money case: a model-keyed SPEND CAP refuses the arm at the gate")
    void aModelKeyedSpendCapRefusesAtTheGate() {
        LimitRule cap = new LimitRule(UUID.nameUUIDFromBytes(("model-cap" + orgId).getBytes()),
                orgScope, Map.of(LimitAttribute.MODEL, "kimi-k2.6"), List.of(LimitAttribute.SCOPE),
                LimitAmount.COST, new BigDecimal("0.001"),
                new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, 1)),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(cap));

        RequestBudgetGate gate = gate(engine(), true);
        BudgetGate.Attempt attempt = gate.reserve("kimi-k2.6");   // est 0.01 vs cap 0.001

        assertThat(attempt.modelLimit())
                .as("a spend cap keyed to a model is the case an operator would least expect "
                        + "to have a gap - and the one where silence costs real money")
                .isNotNull();
    }

    @Test
    @DisplayName("a Target request never consults the gate: its model rules reserved at admission")
    void aTargetRequestNeverConsultsTheGate() {
        LimitRuleEngine engine = mock(LimitRuleEngine.class);
        RequestBudgetGate gate = gate(engine, false);   // Target ⇒ modelRules=false

        assertThat(gate.reserve("kimi-k2.6").modelLimit()).isNull();
        verify(engine, never()).attemptForModel(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("store down: the model gate fails OPEN like every rate limit - never a stuck group")
    @SuppressWarnings("unchecked")
    void storeErrorFailsOpen() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRequestsRule("1", LimitAction.BLOCK)));
        // A real engine whose executor throws: attemptForModel must catch, mark storeErrored,
        // and the gate must treat that as no-verdict (rate limits fail open - the engine's own
        // documented posture; the budget's fail-closed rides the ledger oracle, not this gate).
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, java.time.Clock.systemUTC())), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> regProvider = mock(ObjectProvider.class);
        when(regProvider.getIfAvailable()).thenReturn(reg);
        dev.pointsman.gateway.redis.RedisScriptExecutor broken =
                mock(dev.pointsman.gateway.redis.RedisScriptExecutor.class, inv -> {
                    throw new RuntimeException("redis down");
                });
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> brokenProvider = mock(ObjectProvider.class);
        when(brokenProvider.getIfAvailable()).thenReturn(broken);
        LimitRuleEngine down = new LimitRuleEngine(snapshot, props, regProvider, brokenProvider,
                meters, java.time.Clock.systemUTC(), new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                        new RateLimitProperties()));

        assertThat(gate(down, true).reserve("kimi-k2.6").modelLimit()).isNull();
    }
}
