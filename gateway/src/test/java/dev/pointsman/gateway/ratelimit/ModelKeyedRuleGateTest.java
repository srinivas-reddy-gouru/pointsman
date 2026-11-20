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

    private LimitRuleEngine engine() {
        return engine(java.time.Clock.systemUTC());
    }

    @SuppressWarnings("unchecked")
    private LimitRuleEngine engine(java.time.Clock clock) {
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, clock)), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);
        return new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, clock,
                new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                        new RateLimitProperties()), new InMemoryBudgetTrustStore());
    }

    private IdentityBundle bundle() {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private static Requirements textOnly() {
        return new Requirements(Set.of(), false, false, false, 100, null);
    }

    private RequestBudgetGate gate(LimitRuleEngine engine, String admissionModel, String sessionId) {
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), meters,
                bundle(), textOnly(), registry, 100, 50, Optional.empty(),
                null, RuleCostVerdict.UNSPOKEN, false, null,
                engine, orgPath, admissionModel, sessionId);
    }

    private RequestBudgetGate gate(LimitRuleEngine engine, boolean group) {
        return gate(engine, group ? null : "kimi-k2.6", null);
    }

    /** gb1: a GROUP gate whose shared caps admitted at {@code bound} (null = no binding). */
    private RequestBudgetGate boundGate(BigDecimal bound) {
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), meters,
                bundle(), textOnly(), registry, 100, 50, Optional.of(new BigDecimal("1.00")),
                null, RuleCostVerdict.ADMIT, false, null,
                null, orgPath, null, null, BudgetFailureMode.DENY, 1,
                new java.util.concurrent.Semaphore(4), bound);
    }

    @Test
    @DisplayName("gb1: a group arm dearer than what admission reserved on the shared cap is denied before dispatch")
    void aGroupArmDearerThanTheSharedReservationIsDenied() {
        when(registry.isPriced("cheap-m")).thenReturn(true);
        when(registry.cost("cheap-m", 100, 50)).thenReturn(new BigDecimal("0.002000"));
        RequestBudgetGate gate = boundGate(new BigDecimal("0.002"));
        assertThat(gate.reserve("kimi-k2.6").allowed()).as("0.010 > the 0.002 the shared cap holds").isFalse();
        assertThat(meters.counter(RequestBudgetGate.GROUP_ARM_OVER_RESERVATION).count()).isEqualTo(1.0);
        assertThat(gate.reserve("cheap-m").allowed()).as("within the reservation").isTrue();
        assertThat(boundGate(new BigDecimal("0.010")).reserve("kimi-k2.6").allowed()).as("at the reservation").isTrue();
        assertThat(boundGate(null).reserve("kimi-k2.6").allowed()).as("no binding: unchanged").isTrue();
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
    @DisplayName("a composite session+model rule binds at the gate - it matched in NEITHER moment before")
    void aCompositeSessionAndModelRuleBindsAtTheGate() {
        // applies_when {session, model}: admission had the session but a null model; the gate had
        // the model but (pre-fix) a null session - the rule governed nothing on group traffic.
        // A user who writes a rule expects it validated however the request routes.
        LimitRule composite = new LimitRule(
                UUID.nameUUIDFromBytes(("session-model" + orgId).getBytes()), orgScope,
                Map.of(LimitAttribute.MODEL, "kimi-k2.6", LimitAttribute.SESSION, "sess-1"),
                List.of(LimitAttribute.SCOPE), LimitAmount.REQUESTS, new BigDecimal("1"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(composite));

        RequestBudgetGate gate = gate(engine(), null, "sess-1");
        assertThat(gate.reserve("kimi-k2.6").modelLimit()).isNull();
        assertThat(gate.reserve("kimi-k2.6").modelLimit())
                .as("the session must reach the gate's resolution or the composite rule is a "
                        + "confirmed value nobody honours - one attribute narrower than the "
                        + "group-traffic gap this gate closed")
                .isNotNull();
    }

    @Test
    @DisplayName("a direct request's FALLBACK arm is governed by its own model-keyed rules")
    void aFallbackArmOnADirectRequestIsGovernedByItsOwnModelRules() {
        // Admission on a Target reserved the ORIGINAL model's rules; when the ladder hops to a
        // different model, that arm's model-keyed rules were never matched anywhere - the mirror
        // of the group gap. The gate must check any arm whose model differs from admission's.
        LimitRule fallbackRule = new LimitRule(
                UUID.nameUUIDFromBytes(("fallback-rule" + orgId).getBytes()), orgScope,
                Map.of(LimitAttribute.MODEL, "claude-haiku-4-5"), List.of(LimitAttribute.SCOPE),
                LimitAmount.REQUESTS, new BigDecimal("1"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(fallbackRule));

        RequestBudgetGate gate = gate(engine(), "gpt-4o-mini", null);   // Target: admission saw gpt-4o-mini
        assertThat(gate.reserve("gpt-4o-mini").modelLimit())
                .as("the admission model itself stays gate-free: reserved once, at admission")
                .isNull();
        assertThat(gate.reserve("claude-haiku-4-5").modelLimit()).isNull();
        assertThat(gate.reserve("claude-haiku-4-5").modelLimit())
                .as("the ladder hop's own rule must bind - a fallback serve is still a request "
                        + "to that model")
                .isNotNull();
    }

    @Test
    @DisplayName("THE COMPLETENESS INVARIANT: moment two carries every attribute moment one carried")
    void momentTwoCarriesEveryAttributeMomentOneCarried() {
        // The structural guard behind the session fix: a rule keyed on EVERY attribute the
        // request carries - principal, credential, session, AND model - must bind at the gate.
        // If a future attribute reaches moment-one resolution but is not threaded to moment two,
        // its composite-with-model rules silently unbind (the session gap's exact mechanism) and
        // this pin goes red instead. Update this rule when the attribute vocabulary grows.
        UUID userId = UUID.randomUUID();
        LimitRule everything = new LimitRule(
                UUID.nameUUIDFromBytes(("all-attrs" + orgId).getBytes()), orgScope,
                Map.of(LimitAttribute.MODEL, "kimi-k2.6",
                        LimitAttribute.SESSION, "sess-1",
                        LimitAttribute.PRINCIPAL, userId.toString(),
                        LimitAttribute.CREDENTIAL, keyId.toString()),
                List.of(LimitAttribute.SCOPE), LimitAmount.REQUESTS, new BigDecimal("1"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(everything));
        IdentityBundle full = TestBundles.bundle(keyId, true, orgId, null, userId,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());

        RequestBudgetGate gate = new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE),
                meters, full, textOnly(), registry, 100, 50, Optional.empty(),
                null, RuleCostVerdict.UNSPOKEN, false, null,
                engine(), orgPath, null, "sess-1");

        assertThat(gate.reserve("kimi-k2.6").modelLimit()).isNull();
        assertThat(gate.reserve("kimi-k2.6").modelLimit())
                .as("every moment-one attribute must survive to moment two, or composite rules "
                        + "unbind silently")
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
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    /** A real engine whose executor throws: attemptForModel must catch and mark storeErrored, having resolved the arm's
     *  model-keyed counters from the snapshot first. */
    @SuppressWarnings("unchecked")
    private LimitRuleEngine engineWithTheStoreDown() {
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
        return new LimitRuleEngine(snapshot, props, regProvider, brokenProvider,
                meters, java.time.Clock.systemUTC(), new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                        new RateLimitProperties()), new InMemoryBudgetTrustStore());
    }

    @Test
    @DisplayName("store down: a model-keyed REQUESTS rule fails OPEN like every rate limit - never a stuck group")
    void storeErrorOnAModelKeyedRequestsRuleFailsOpen() {
        // Changed by the review of the stores smoke: this used to refuse with budget_unverifiable because the gate could
        // not tell whether a spend cap applied. It now knows from the resolved counters that none does.
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRequestsRule("1", LimitAction.BLOCK)));
        assertThat(gate(engineWithTheStoreDown(), true).reserve("kimi-k2.6").allowed())
                .as("no spend cap governs this arm, so the rate side's fail-open posture decides")
                .isTrue();
    }

    @Test
    @DisplayName("store down: a model-keyed SPEND cap refuses the arm as unverifiable, with no oracle to ask")
    void storeErrorOnAModelKeyedSpendCapRefusesAsUnverifiable() {
        LimitRule cap = new LimitRule(UUID.nameUUIDFromBytes(("model-cap-down" + orgId).getBytes()),
                orgScope, Map.of(LimitAttribute.MODEL, "kimi-k2.6"), List.of(LimitAttribute.SCOPE),
                LimitAmount.COST, new BigDecimal("100"),
                new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, 1)),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(cap));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate(engineWithTheStoreDown(), true).reserve("kimi-k2.6"))
                .isInstanceOf(dev.pointsman.gateway.exception.BudgetUnverifiableException.class);
    }

    // -- The refusal memory: the eligibility half of the two-moment model --------
    // Not penalizing a ModelRuleLimited is ruled and right (capacity is not quality), but the
    // consequence was that a decisive posterior re-picked the limited arm on EVERY request and
    // paid the elimination every time - the bandit had no channel for "currently unusable".
    // The memory closes it: the ENGINE writes at moment-two refusals (where rule knowledge
    // lives), the pre-strategy narrowing only READS - advisory, fail-open, scope-local, on the
    // rule's own clock. reserve() stays the sole enforcement point.

    private static final dev.pointsman.gateway.routing.strategy.RouteCandidate KIMI =
            dev.pointsman.gateway.routing.strategy.RouteCandidate.of("moonshot", "kimi-k2.6");
    private static final dev.pointsman.gateway.routing.strategy.RouteCandidate GPT =
            dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini");

    private RequestBudgetGate gateAt(LimitRuleEngine engine, ScopePath path,
                                     IdentityBundle bundle, String sessionId) {
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), meters,
                bundle, textOnly(), registry, 100, 50, Optional.empty(),
                null, RuleCostVerdict.UNSPOKEN, false, null,
                engine, path, null, sessionId);
    }

    @Test
    @DisplayName("M-MEMORY-REMEMBERS: a refused arm is narrowed from the next request's candidates")
    void aRefusedArmIsNarrowedFromTheNextRequestsCandidates() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRequestsRule("1", LimitAction.BLOCK)));
        LimitRuleEngine engine = engine();
        RequestBudgetGate first = gate(engine, true);
        assertThat(first.reserve("kimi-k2.6").modelLimit()).isNull();
        assertThat(first.reserve("kimi-k2.6").modelLimit())
                .as("the refusal that writes the memory").isNotNull();

        RequestBudgetGate next = gate(engine, true);   // the NEXT request, same scope
        assertThat(next.filterRuleBlocked(List.of(KIMI, GPT), false))
                .as("the strategy must not be offered an arm the gate just refused and will "
                        + "certainly refuse again - the wasted pick was the whole cost")
                .containsExactly(GPT);
    }

    @Test
    @DisplayName("M-MEMORY-SCOPE-LOCAL: one org's refusal never narrows another org's candidates")
    void oneOrgsRefusalNeverNarrowsAnotherOrgs() {
        // THE reason the 429 cooldown could not be reused: a model rule is scope-local. Org B
        // never wrote the rule; excluding the model for it would be the cooldown's globalness
        // smuggled into a scoped control.
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRequestsRule("1", LimitAction.BLOCK)));
        LimitRuleEngine engine = engine();
        RequestBudgetGate a = gate(engine, true);
        a.reserve("kimi-k2.6");
        assertThat(a.reserve("kimi-k2.6").modelLimit()).isNotNull();

        UUID orgB = UUID.randomUUID();
        when(snapshot.rulesAt(Derivation.orgScopeId(orgB))).thenReturn(List.of());
        IdentityBundle bundleB = TestBundles.bundle(UUID.randomUUID(), true, orgB, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
        RequestBudgetGate b = gateAt(engine, ScopePathShadow.derive(null, orgB).path(), bundleB, null);
        assertThat(b.filterRuleBlocked(List.of(KIMI, GPT), false))
                .containsExactly(KIMI, GPT);
    }

    @Test
    @DisplayName("M-MEMORY-EXPIRES: the memory expires on the refusal's own clock and the arm returns")
    void theMemoryExpiresAndTheArmReturns() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRequestsRule("1", LimitAction.BLOCK)));
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atDefault();
        LimitRuleEngine engine = engine(clock);
        RequestBudgetGate refused = gate(engine, true);
        refused.reserve("kimi-k2.6");
        assertThat(refused.reserve("kimi-k2.6").modelLimit()).isNotNull();
        assertThat(gate(engine, true).filterRuleBlocked(List.of(KIMI, GPT), false))
                .containsExactly(GPT);

        // a BLOCK refusal derives no time-to-room, so it remembers for the block TTL default
        clock.advanceMillis(props.getRefusalMemoryBlockTtlMillis() + 1);
        assertThat(gate(engine, true).filterRuleBlocked(List.of(KIMI, GPT), false))
                .as("expiry is the rule's clock, not a permanent exclusion - the arm re-probes")
                .containsExactly(KIMI, GPT);
    }

    @Test
    @DisplayName("M-MEMORY-FAIL-OPEN: all candidates remembered-blocked leaves the full set standing")
    void allCandidatesBlockedLeavesTheFullSetStanding() {
        LimitRule kimiRule = modelRequestsRule("1", LimitAction.BLOCK);
        LimitRule gptRule = new LimitRule(UUID.nameUUIDFromBytes(("gpt-rule" + orgId).getBytes()),
                orgScope, Map.of(LimitAttribute.MODEL, "gpt-4o-mini"), List.of(LimitAttribute.SCOPE),
                LimitAmount.REQUESTS, new BigDecimal("1"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(kimiRule, gptRule));
        when(registry.isPriced("gpt-4o-mini")).thenReturn(true);
        when(registry.cost("gpt-4o-mini", 100, 50)).thenReturn(new BigDecimal("0.010000"));
        LimitRuleEngine engine = engine();
        RequestBudgetGate g = gate(engine, true);
        g.reserve("kimi-k2.6");
        assertThat(g.reserve("kimi-k2.6").modelLimit()).isNotNull();
        g.reserve("gpt-4o-mini");
        assertThat(g.reserve("gpt-4o-mini").modelLimit()).isNotNull();

        assertThat(gate(engine, true).filterRuleBlocked(List.of(KIMI, GPT), false))
                .as("advisory means advisory: an empty narrowing returns the FULL set and the "
                        + "gate decides - the memory must never become a second enforcement point")
                .containsExactly(KIMI, GPT);
    }

    @Test
    @DisplayName("a session-scoped refusal narrows only that session's candidates")
    void aSessionScopedRefusalNarrowsOnlyThatSession() {
        // applies_when {model, session}: the refusing counter's identity mentions SESSION, so
        // the memory entry carries the session - another caller's session keeps the arm.
        LimitRule composite = new LimitRule(
                UUID.nameUUIDFromBytes(("session-model" + orgId).getBytes()), orgScope,
                Map.of(LimitAttribute.MODEL, "kimi-k2.6", LimitAttribute.SESSION, "sess-1"),
                List.of(LimitAttribute.SCOPE), LimitAmount.REQUESTS, new BigDecimal("1"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(composite));
        LimitRuleEngine engine = engine();
        RequestBudgetGate sess1 = gate(engine, null, "sess-1");
        sess1.reserve("kimi-k2.6");
        assertThat(sess1.reserve("kimi-k2.6").modelLimit()).isNotNull();

        assertThat(gate(engine, null, "sess-2").filterRuleBlocked(List.of(KIMI, GPT), false))
                .as("the rule binds per session; the memory must not be coarser than the rule")
                .containsExactly(KIMI, GPT);
        assertThat(gate(engine, null, "sess-1").filterRuleBlocked(List.of(KIMI, GPT), false))
                .containsExactly(GPT);
    }

    @Test
    @DisplayName("a Target is never narrowed - the pinned model's 429 stays honest")
    void aTargetIsNeverNarrowed() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRequestsRule("1", LimitAction.BLOCK)));
        LimitRuleEngine engine = engine();
        RequestBudgetGate g = gate(engine, true);
        g.reserve("kimi-k2.6");
        assertThat(g.reserve("kimi-k2.6").modelLimit()).isNotNull();

        assertThat(gate(engine, true).filterRuleBlocked(List.of(KIMI, GPT), true))
                .as("a named model is refused honestly at the gate, never silently substituted")
                .containsExactly(KIMI, GPT);
    }
}
