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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The limits engine's pins, against real Redis: the rules decide alone now, so what these hold is
 * the DECISION - the atomic all-or-nothing reservation, which counter runs out, the remaining
 * numbers the headers show, the calendar accumulation the whole arc was for - and the accounting
 * lifecycle (reserve the estimate, reconcile to the truth). The column counters these pins once
 * compared against are gone; the comparison's job ended when the estate flipped on rule verdicts.
 */
class LimitRuleEngineTest extends AbstractRedisStrategyTest {

    /** Mid-month, mid-week, midday UTC: no calendar boundary coincides with a test instant. */
    private static final java.time.Instant MID_MONTH = java.time.Instant.parse("2026-08-15T12:00:00Z");

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();
    private final UUID keyId = UUID.randomUUID();

    private RateLimitProperties props;
    private LimitRuleSnapshot snapshot;
    private SimpleMeterRegistry meters;
    /** One deployment's trust store: every engine a test builds shares it, as replicas share PostgreSQL. */
    private InMemoryBudgetTrustStore trust;

    @BeforeEach
    void setUp() {
        trust = new InMemoryBudgetTrustStore();
        props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // frozen: no refill during the test
        props.setTpmWindowMillis(86_400_000);
        snapshot = mock(LimitRuleSnapshot.class);
        meters = new SimpleMeterRegistry();
    }

    @SuppressWarnings("unchecked")
    private LimitRuleEngine engine(java.time.Clock clock, DefaultKeyCeilingRules defaultKey) {
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, clock)), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);
        return new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, clock, new PlatformCeilingRules(props), defaultKey, trust);
    }

    private LimitRuleEngine engine(java.time.Clock clock) {
        return engine(clock, noDefaultKey());
    }

    private static DefaultKeyCeilingRules noDefaultKey() {
        return new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                new RateLimitProperties());
    }

    private static DefaultKeyCeilingRules defaultKeyConfig(Integer rpm, Integer tpm, String budgetUsd) {
        return new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null,
                new dev.pointsman.gateway.tenancy.AuthProperties.DefaultKey(
                        budgetUsd == null ? null : new BigDecimal(budgetUsd), rpm, tpm, null)),
                new RateLimitProperties());
    }

    private IdentityBundle bundle(int rpmLimit, int tpmLimit) {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, new Limits(null), List.of());
    }

    /** The shared anonymous consumer: the ONE bundle with no credential. */
    private static IdentityBundle anonBundle() {
        return TestBundles.bundle(null, true, null, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    /** The capability shape: count_by [principal], applies_when naming NOBODY - every person in
     *  the scope gets their own counter at the same budget. */
    private LimitRule perPersonRule(UUID scope, String seed, String budget) {
        return new LimitRule(UUID.nameUUIDFromBytes((seed + orgId).getBytes()), scope,
                Map.of(), List.of(LimitAttribute.PRINCIPAL), LimitAmount.REQUESTS,
                new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);
    }

    private IdentityBundle personBundle(UUID userId) {
        return TestBundles.bundle(keyId, true, orgId, null, userId,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    /** A qualified counter's consumption: the qualifier rides the counter key's model slot. */
    private long usedQualified(String bucketKeyScope, String qualifier, long capacity) {
        String stored = (String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(bucketKeyScope, qualifier,
                        CounterKey.UNQUALIFIED)), "tokens");
        return stored == null ? -1 : capacity - (long) Double.parseDouble(stored);
    }

    /** A rule that THROTTLES at its number: short of room it derives a wait, never refuses
     *  outright. */
    private LimitRule throttleRule(String seed, String budget) {
        return new LimitRule(UUID.nameUUIDFromBytes((seed + orgId).getBytes()), orgScope,
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.THROTTLE, LimitAttribute.SCOPE, null);
    }

    /** A clock the hold hook can STEP - the throttle pins advance it by the held millis instead
     *  of sleeping, so derived-wait arithmetic is exact and the pins never race real time. */
    private static java.time.Clock steppingClock(long[] millis) {
        return new java.time.Clock() {
            @Override public java.time.ZoneId getZone() {
                return java.time.ZoneOffset.UTC;
            }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) {
                return this;
            }
            @Override public java.time.Instant instant() {
                return java.time.Instant.ofEpochMilli(millis[0]);
            }
            @Override public long millis() {
                return millis[0];
            }
        };
    }

    /** The engine with {@code hold} overridden - the seam the room-taken pin uses, same
     *  precedent as {@code resolveFor} in the failure-posture pin. */
    @SuppressWarnings("unchecked")
    private LimitRuleEngine engineWithHold(java.time.Clock clock,
                                           java.util.function.LongConsumer onHold) {
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, clock)), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);
        return new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, clock, new PlatformCeilingRules(props), noDefaultKey(), trust) {
            @Override
            protected void hold(long millis) {
                onHold.accept(millis);
            }
        };
    }

    /** A rule that DEGRADES at its number: over it, traffic falls to the named target. */
    private LimitRule degradeRule(String seed, Map<LimitAttribute, String> appliesWhen,
                                  String budget, String target) {
        return new LimitRule(UUID.nameUUIDFromBytes((seed + orgId).getBytes()), orgScope,
                appliesWhen, List.of(), LimitAmount.REQUESTS, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.DEGRADE, LimitAttribute.SCOPE, null, target);
    }

    /** A rule that HALTS THE SESSION at its number. Counts by (CREDENTIAL, SESSION), not by
     *  session alone: callers choose their session values, and a bare per-session counter at a
     *  shared scope would pool strangers' traffic under whichever ids collide - the same hazard
     *  the credential-scoped marker exists for, one layer down. */
    private LimitRule haltRule(String budget, java.time.Duration halt) {
        return new LimitRule(UUID.nameUUIDFromBytes(("halt-rule-" + orgId).getBytes()), orgScope,
                Map.of(), List.of(LimitAttribute.CREDENTIAL, LimitAttribute.SESSION),
                LimitAmount.REQUESTS, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.HALT_SESSION, LimitAttribute.SESSION, halt);
    }

    /** A rule that WARNS at its number: counts and emits, never refuses. */
    private LimitRule warnRule(String budget) {
        return new LimitRule(UUID.nameUUIDFromBytes(("warn-rule-" + orgId).getBytes()),
                orgScope, Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.WARN, LimitAttribute.SCOPE, null);
    }

    private double warnedCount() {
        var counter = meters.find(LimitRuleEngine.WARNED).counter();
        return counter == null ? 0 : counter.count();
    }

    /** A rule NAMING A MODEL: governs only that model's traffic, stacks with the unqualified. */
    private LimitRule modelRule(String model, String budget) {
        return new LimitRule(UUID.nameUUIDFromBytes(("model-rule-" + model + orgId).getBytes()),
                orgScope, Map.of(LimitAttribute.MODEL, model), List.of(),
                LimitAmount.REQUESTS, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    @Test
    @DisplayName("ARC D: a rule at an AUTHORED tree scope on the path enforces - a scope the engine cannot label is still a scope")
    void authoredDeepScopeRuleEnforces() {
        // The deep-path blocker found by the Arc D census: levelOf() returned null for a scope
        // that is not the org's, the app's, the platform's or the default key's - and a null
        // level made track() drop the counter SILENTLY, unenforced. An authored scope (Arc A)
        // is exactly such a scope, and a budget set there was recorded and never applied - the
        // lying-controls shape, one layer down. RED before the fix: the third request sailed
        // through the budget of two.
        UUID deepScope = UUID.randomUUID();   // authored: derivable from NO bundle identifier
        ScopePath deepPath = new ScopePath(List.of(
                new dev.pointsman.gateway.core.scope.ScopeRef(deepScope,
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.GROUP),
                new dev.pointsman.gateway.core.scope.ScopeRef(orgScope,
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.TENANT),
                new dev.pointsman.gateway.core.scope.ScopeRef(Derivation.rootScopeId(),
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.PLATFORM)));
        when(snapshot.rulesAt(deepScope)).thenReturn(List.of(new LimitRule(
                UUID.randomUUID(), deepScope, Map.of(), List.of(), LimitAmount.REQUESTS,
                new BigDecimal("2"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null)));
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, deepPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, deepPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, deepPath, 0, null).wouldRefuse())
                .as("the deep budget must refuse the third request - it was silently dropped "
                        + "before the levelOf fix - and name its level in the same vocabulary as "
                        + "the chain's (an authored scope on a path is a GROUP); the label was "
                        + "the literal word scope, which reached callers as \"(scope scope)\"")
                .isEqualTo("rpm:group");
    }

    /**
     * THE TWO CATEGORIES, PINNED APART. A key OWNS its limit: attached at its chain mirror, it
     * is found on the derived path (flag off) and on the stored deep path (flag on) alike. A key
     * INHERITS a rule authored at its home: found on the deep path only - that difference is the
     * flag's actual job, and moving the owned rule must not quietly change it.
     */
    @Test
    @DisplayName("OWNED FOLLOWS THE KEY, INHERITED FOLLOWS THE HOME: the mirror rule binds on both paths, the team rule on the stored one")
    void ownedLimitsFollowTheKeyAndInheritedRulesFollowTheHome() {
        UUID deepScope = UUID.randomUUID();
        ScopePath derivedPath = new ScopePath(List.of(
                new dev.pointsman.gateway.core.scope.ScopeRef(orgScope,
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.TENANT),
                new dev.pointsman.gateway.core.scope.ScopeRef(Derivation.rootScopeId(),
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.PLATFORM)));
        ScopePath storedPath = new ScopePath(List.of(
                new dev.pointsman.gateway.core.scope.ScopeRef(deepScope,
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.GROUP),
                new dev.pointsman.gateway.core.scope.ScopeRef(orgScope,
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.TENANT),
                new dev.pointsman.gateway.core.scope.ScopeRef(Derivation.rootScopeId(),
                        dev.pointsman.gateway.core.scope.ScopeRef.Kind.PLATFORM)));
        LimitRule ownedAtMirror = new LimitRule(Derivation.limitRuleId("key", "rpm", keyId), orgScope,
                Map.of(LimitAttribute.CREDENTIAL, keyId.toString()), List.of(LimitAttribute.CREDENTIAL),
                LimitAmount.REQUESTS, new BigDecimal("2"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.CREDENTIAL, null);
        LimitRule inheritedAtHome = new LimitRule(UUID.randomUUID(), deepScope, Map.of(), List.of(),
                LimitAmount.REQUESTS, new BigDecimal("50"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(ownedAtMirror));
        when(snapshot.rulesAt(deepScope)).thenReturn(List.of(inheritedAtHome));
        Map<LimitAttribute, String> attrs = Map.of(LimitAttribute.CREDENTIAL, keyId.toString());

        List<dev.pointsman.gateway.core.limit.LimitCounter> onDerived =
                dev.pointsman.gateway.core.limit.LimitResolver.resolve(derivedPath, attrs, snapshot::rulesAt);
        List<dev.pointsman.gateway.core.limit.LimitCounter> onStored =
                dev.pointsman.gateway.core.limit.LimitResolver.resolve(storedPath, attrs, snapshot::rulesAt);

        assertThat(onDerived).extracting(c -> c.ruleScopeId())
                .as("flag off: the key's own limit is on the walk; the team's rule is not")
                .containsExactly(orgScope);
        assertThat(onStored).extracting(c -> c.ruleScopeId())
                .as("flag on: both - the owned limit still, and the inherited rule now")
                .containsExactlyInAnyOrder(orgScope, deepScope);
    }

    private LimitRule orgRule(String kind, LimitAmount amount, String budget) {
        return new LimitRule(Derivation.limitRuleId("org", kind, orgId), orgScope,
                Map.of(), List.of(), amount, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private LimitRule ruleAt(UUID org, String kind, LimitAmount amount, String budget) {
        return new LimitRule(Derivation.limitRuleId("org", kind, org), Derivation.orgScopeId(org),
                Map.of(), List.of(), amount, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private static LimitWindow calendarWindow(LimitWindow.Unit unit, Integer day) {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, unit,
                new dev.pointsman.gateway.core.limit.CalendarAnchor(
                        java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, day));
    }

    private LimitRule orgCostRule(String budget, LimitWindow window) {
        return new LimitRule(Derivation.limitRuleId("org", "budget", orgId), orgScope,
                Map.of(), List.of(), LimitAmount.COST, new BigDecimal(budget), window,
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private IdentityBundle budgetBundle() {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private String costRuleKey(LimitWindow window) {
        return orgRuleKey(orgId, Derivation.limitRuleId("org", "budget", orgId)
                + ":" + dev.pointsman.gateway.core.limit.CalendarBucket.of(window, MID_MONTH).id());
    }

    /**
     * The production key of a rule attached at an ORG scope. The tag is the org itself, because an
     * org is the TENANT node of every path through it - so every counter this test reads shares
     * one slot, which is the property the cluster route rests on.
     */
    private static String orgRuleKey(UUID org, Object ruleIdOrSuffix) {
        return CounterSlot.tagged(Derivation.orgScopeId(org).toString(),
                LimitRuleEngine.KEY_PREFIX + ruleIdOrSuffix);
    }

    private long used(String bucketKeyScope, long capacity) {
        String stored = (String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(bucketKeyScope,
                        CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED)), "tokens");
        return capacity - (long) Double.parseDouble(stored);
    }

    private long usedOrAbsent(String bucketKeyScope, long capacity) {
        String stored = (String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(bucketKeyScope,
                        CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED)), "tokens");
        return stored == null ? -1 : capacity - (long) Double.parseDouble(stored);
    }

    private long plainValue(String key) {
        String v = raw.opsForValue().get(key);
        return v == null ? -1 : Long.parseLong(v);
    }

    @Test
    @DisplayName("the accounting lifecycle: requests burn on attempt, tokens reserve the estimate and reconcile to the truth")
    void lifecycleReservesAndReconciles() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100"),
                orgRule("tpm", LimitAmount.TOKENS, "10000")));
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(100, 10_000);

        for (int i = 0; i < 3; i++) {
            LimitRuleEngine.Count count = engine.attempt(bundle, orgPath, 500, null);
            assertThat(count.wouldRefuse()).isNull();
            count.reconcile(700, null);              // the truth is LARGER than the estimate
        }

        assertThat(used(orgRuleKey(orgId, Derivation.limitRuleId("org", "rpm", orgId)), 100))
                .as("requests: 3 attempts").isEqualTo(3);
        assertThat(used(orgRuleKey(orgId, Derivation.limitRuleId("org", "tpm", orgId)), 10_000))
                .as("tokens: 3 x 700 AFTER reconciliation - the reserved 500 replaced by the truth")
                .isEqualTo(2_100);
    }

    @Test
    @DisplayName("ALL OR NONE: a counter with no room leaves the others untouched, proven by reading them after")
    void counterWithNoRoomLeavesOthersUntouched() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100"),
                orgRule("tpm", LimitAmount.TOKENS, "300"),
                orgCostRule("100", calendarWindow(LimitWindow.Unit.DAY, null))));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);

        LimitRuleEngine.Count count = engine.attempt(bundle, orgPath, 400, new BigDecimal("0.05"));

        assertThat(count.wouldRefuse())
                .as("the operation says WHICH counter ran out")
                .isEqualTo("tpm:org");
        assertThat(usedOrAbsent(orgRuleKey(orgId, Derivation.limitRuleId("org", "rpm", orgId)), 100))
                .as("the request counter was never touched - not even created")
                .isEqualTo(-1);
        assertThat(plainValue(costRuleKey(calendarWindow(LimitWindow.Unit.DAY, null))))
                .as("the cost counter was never touched")
                .isEqualTo(-1);
    }

    @Test
    @DisplayName("THE CONCURRENCY PIN: two requests arrive together where only one fits - exactly one reserves, the other is told which counter ran out")
    void twoConcurrentRequestsWhereOnlyOneFits() throws InterruptedException {
        final int rounds = 200;
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        for (int round = 0; round < rounds; round++) {
            UUID org = UUID.randomUUID();
            UUID orgScopeId = Derivation.orgScopeId(org);
            ScopePath path = ScopePathShadow.derive(null, org).path();
            when(snapshot.rulesAt(orgScopeId)).thenReturn(List.of(
                    ruleAt(org, "rpm", LimitAmount.REQUESTS, "100"),
                    ruleAt(org, "tpm", LimitAmount.TOKENS, "500")));
            IdentityBundle bundle = TestBundles.bundle(keyId, true, org, null, null,
                    Limits.NONE, Limits.NONE, Limits.NONE, new Limits(null), List.of());

            var barrier = new java.util.concurrent.CyclicBarrier(2);
            String[] refused = new String[2];
            int reservedCount = countAdmitted(2, idx -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                LimitRuleEngine.Count c = engine.attempt(bundle, path, 400, null);
                refused[idx] = c.wouldRefuse();
                return c.wouldRefuse() == null;
            });

            assertThat(reservedCount).as("round %d: exactly one reserves", round).isEqualTo(1);
            assertThat(used(orgRuleKey(org, Derivation.limitRuleId("org", "tpm", org)), 500))
                    .as("round %d: the token counter holds ONE reservation", round).isEqualTo(400);
            assertThat(used(orgRuleKey(org, Derivation.limitRuleId("org", "rpm", org)), 100))
                    .as("round %d: the loser burned NO request - all or nothing under the race", round)
                    .isEqualTo(1);
            assertThat(refused[0] == null ? refused[1] : refused[0])
                    .as("round %d: the loser is told which counter ran out", round)
                    .isEqualTo("tpm:org");
        }
    }

    @Test
    @DisplayName("A CONFIGURED PLATFORM CEILING REFUSES WHEN EXCEEDED - enforced at level global")
    void platformCeilingRefusesWhenExceeded() {
        props.setGlobalRpm(2L);   // BEFORE synthesis: the ceiling exists when the property does
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse())
                .as("the third request exceeds the gateway-wide ceiling of two")
                .isEqualTo("rpm:global");
    }

    @Test
    @DisplayName("THE MEASURED CHANGE DECIDES: a monthly budget accumulates across its period - a day later the spend is still there")
    void monthlyBudgetAccumulatesAcrossItsPeriod() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        IdentityBundle bundle = budgetBundle();

        LimitRuleEngine dayOne = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        LimitRuleEngine.Count first = dayOne.attempt(bundle, orgPath, 0, new BigDecimal("0.9"));
        assertThat(first.wouldRefuse()).isNull();
        first.reconcile(0, new BigDecimal("0.9"));

        LimitRuleEngine dayTwo = engine(java.time.Clock.fixed(
                MID_MONTH.plus(java.time.Duration.ofDays(1)), java.time.ZoneOffset.UTC));
        LimitRuleEngine.Count second = dayTwo.attempt(bundle, orgPath, 0, new BigDecimal("0.2"));
        assertThat(second.wouldRefuse())
                .as("yesterday's 0.9 still counts against the month: 0.9 + 0.2 > 1.0")
                .isEqualTo("budget:org");
        assertThat(second.costVerdict()).isEqualTo(RuleCostVerdict.REFUSE);

        // and where no cost rule resolves at all, the verdict is UNSPOKEN, never REFUSE
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of());
        assertThat(dayTwo.attempt(bundle, orgPath, 0, new BigDecimal("0.2")).costVerdict())
                .isEqualTo(RuleCostVerdict.UNSPOKEN);
    }

    @Test
    @DisplayName("BUDGET REMAINING REFLECTS THE CALENDAR PERIOD - and the cost bucket expires after its period plus grace")
    void budgetRemainingReflectsTheCalendarPeriodAndBucketExpires() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        IdentityBundle bundle = budgetBundle();

        // spend from EARLIER IN THE MONTH - inside the calendar period, outside any tumbling day. Accrued
        // through a reservation, as a deployment accrues it: a counter written straight into Redis now
        // predates the fence and refuses rather than being read (see the fence pins below).
        LimitRuleEngine earlier = engine(java.time.Clock.fixed(
                MID_MONTH.minus(java.time.Duration.ofDays(10)), java.time.ZoneOffset.UTC));
        earlier.attempt(bundle, orgPath, 0, new BigDecimal("0.9")).reconcile(0, new BigDecimal("0.9"));

        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        LimitRuleEngine.Count count = engine.attempt(bundle, orgPath, 0, new BigDecimal("0.05"));

        assertThat(count.budgetRemaining())
                .as("the TRUTHFUL number: 1.00 - 0.90 spent this month - 0.05 reserved = 0.05 "
                        + "left of the MONTH")
                .contains(new BigDecimal("0.050000"));

        // the bucket outlives its period by the grace, so late reconciliation still lands
        Long ttl = raw.getExpire(costRuleKey(monthly), java.util.concurrent.TimeUnit.MILLISECONDS);
        long remaining = dev.pointsman.gateway.core.limit.CalendarBucket.of(monthly, MID_MONTH)
                .end().toEpochMilli() - MID_MONTH.toEpochMilli();
        assertThat(ttl).isGreaterThan(remaining)
                .isLessThanOrEqualTo(remaining + LimitRuleEngine.BUCKET_GRACE_MILLIS);
    }

    // ---- THE BUDGET FENCE (budget recovery design 4.1) ------------------------------------------

    private String orgTag() {
        return CounterSlot.tenantTagNode(orgPath).toString();
    }

    @Test
    @DisplayName("THE RE-GRANT, CLOSED: a lost cost counter fences the request instead of reading as unspent")
    void aLostCostCounterFencesInsteadOfReGranting() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        IdentityBundle bundle = budgetBundle();
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        engine.attempt(bundle, orgPath, 0, new BigDecimal("0.9")).reconcile(0, new BigDecimal("0.9"));
        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.2")).costVerdict())
                .as("0.9 + 0.2 > 1.0 while the counter is intact").isEqualTo(RuleCostVerdict.REFUSE);

        raw.delete(costRuleKey(monthly));   // Redis lost this counter; the epoch survived

        LimitRuleEngine.Count after = engine.attempt(bundle, orgPath, 0, new BigDecimal("0.2"));
        assertThat(after.costVerdict()).as("never ADMIT against a counter that reads as zero")
                .isEqualTo(RuleCostVerdict.FENCED);
        assertThat(after.fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.COUNTER_LOST);
        assertThat(raw.opsForValue().get(costRuleKey(monthly))).as("nothing re-created").isNull();
        assertThat(trust.fenceOf(orgTag())).as("the fence is durable, not per request")
                .isEqualTo(BudgetTrustStore.FenceReason.COUNTER_LOST);
    }

    @Test
    @DisplayName("A LOST EPOCH after installation fences every cost counter on the tag, and stays fenced")
    void aLostEpochFencesTheTag() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        IdentityBundle bundle = budgetBundle();
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1")).costVerdict())
                .as("a new tag: generation 1 installs its epoch on first use").isEqualTo(RuleCostVerdict.ADMIT);

        raw.delete(List.of(LimitRuleEngine.epochKey(orgTag()), LimitRuleEngine.countersKey(orgTag()),
                costRuleKey(monthly)));   // Redis flushed

        LimitRuleEngine.Count fenced = engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1"));
        assertThat(fenced.costVerdict()).isEqualTo(RuleCostVerdict.FENCED);
        assertThat(fenced.fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.EPOCH_MISSING);
        assertThat(raw.hasKey(LimitRuleEngine.epochKey(orgTag()))).as("a lost epoch is never re-created").isFalse();
        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1")).fenceReason())
                .as("still refused: the store holds the fence").isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
    }

    @Test
    @DisplayName("A PRE-FENCE COUNTER that installation did not adopt fences, and is left as it was")
    void anUnadoptedPreFenceCounterFences() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        raw.opsForValue().set(costRuleKey(monthly), "900000");

        LimitRuleEngine.Count count = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC))
                .attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.05"));

        assertThat(count.fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNINITIALIZED);
        assertThat(raw.opsForValue().get(costRuleKey(monthly))).as("never overwritten with zero").isEqualTo("900000");
    }

    @Test
    @DisplayName("ATTESTATION reopens a fenced tag at the attested balance, in a new generation")
    void attestationReopensAtTheAttestedBalance() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        IdentityBundle bundle = budgetBundle();
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        engine.attempt(bundle, orgPath, 0, new BigDecimal("0.9")).reconcile(0, new BigDecimal("0.9"));
        raw.delete(List.of(LimitRuleEngine.epochKey(orgTag()), LimitRuleEngine.countersKey(orgTag()),
                costRuleKey(monthly)));
        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.05")).costVerdict())
                .isEqualTo(RuleCostVerdict.FENCED);

        // the recovered 0.90, attested at MID_MONTH
        trust.attest(orgTag(), java.util.Map.of(costRuleKey(monthly), 900_000L), MID_MONTH.toEpochMilli());

        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.2")).costVerdict())
                .as("0.90 attested + 0.2 > 1.0: the spend survived the loss").isEqualTo(RuleCostVerdict.REFUSE);
        LimitRuleEngine.Count fits = engine.attempt(bundle, orgPath, 0, new BigDecimal("0.05"));
        assertThat(fits.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(fits.budgetRemaining()).contains(new BigDecimal("0.050000"));

        // NEXT MONTH: a bucket that began after the attestation holds no spend from before it, so it starts at
        // zero rather than fencing at every period boundary for want of an attested balance.
        LimitRuleEngine nextMonth = engine(java.time.Clock.fixed(
                MID_MONTH.plus(java.time.Duration.ofDays(31)), java.time.ZoneOffset.UTC));
        LimitRuleEngine.Count fresh = nextMonth.attempt(bundle, orgPath, 0, new BigDecimal("0.3"));
        assertThat(fresh.fenceReason()).as("a new period after trust is provably new").isNull();
        assertThat(fresh.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
    }

    @Test
    @DisplayName("AFTER AN ATTESTATION, a counter whose period began before it and was not attested still fences")
    void anUnattestedEarlierPeriodFencesAfterAttestation() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        LimitRule second = orgCostRule("1", monthly);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(second));
        trust.fence(orgTag(), 1, BudgetTrustStore.FenceReason.RUN_ID);
        trust.attest(orgTag(), java.util.Map.of(), MID_MONTH.toEpochMilli());   // attested nothing for this counter

        LimitRuleEngine.Count count = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC))
                .attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.05"));

        assertThat(count.fenceReason()).as("this month began before the attestation: no proof, no zero")
                .isEqualTo(BudgetTrustStore.FenceReason.UNINITIALIZED);
    }

    @Test
    @DisplayName("A FENCED ENFORCING cost rule refuses even with rate room; a WARN cost rule stays advisory")
    void warnCostRulesStayAdvisoryUnderAFence() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        LimitRule warn = new LimitRule(UUID.nameUUIDFromBytes(("warn-cost" + orgId).getBytes()), orgScope,
                Map.of(), List.of(), LimitAmount.COST, new BigDecimal("1"), monthly,
                LimitAction.WARN, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(warn));
        IdentityBundle bundle = budgetBundle();
        trust.fence(orgTag(), 1, BudgetTrustStore.FenceReason.RUN_ID);   // the tag is fenced

        LimitRuleEngine.Count count = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC))
                .attempt(bundle, orgPath, 0, new BigDecimal("0.5"));

        assertThat(count.fenceReason()).as("WARN never decides admission (D4)").isNull();
        assertThat(count.costVerdict()).isNotEqualTo(RuleCostVerdict.FENCED);
    }

    @Test
    @DisplayName("A DEFAULT-KEY REQUEST IS RULE-DECIDED - and the config caps never touch an authenticated key")
    void defaultKeyRequestIsRuleDecided() {
        ScopePath anonPath = ScopePathShadow.derive(null, null).path();
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC(), defaultKeyConfig(2, null, null));

        assertThat(engine.attempt(anonBundle(), anonPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(anonBundle(), anonPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(anonBundle(), anonPath, 0, null).wouldRefuse())
                .as("the third keyless request exceeds the configured rpm of two")
                .isEqualTo("rpm:key");

        assertThat(engine.attempt(bundle(100, 10_000), orgPath, 0, null).wouldRefuse())
                .as("an authenticated key never meets the default-key rules")
                .isNull();
    }

    @Test
    @DisplayName("the default-key BUDGET refuses at the configured number - the enforcement pin the wrong-window mutation must redden")
    void defaultKeyBudgetIsRuleDecided() {
        ScopePath anonPath = ScopePathShadow.derive(null, null).path();
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC),
                defaultKeyConfig(null, null, "1.00"));

        LimitRuleEngine.Count first = engine.attempt(anonBundle(), anonPath, 0, new BigDecimal("0.4"));
        assertThat(first.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        first.reconcile(0, new BigDecimal("0.4"));
        engine.attempt(anonBundle(), anonPath, 0, new BigDecimal("0.4"))
                .reconcile(0, new BigDecimal("0.4"));

        LimitRuleEngine.Count third = engine.attempt(anonBundle(), anonPath, 0, new BigDecimal("0.4"));
        assertThat(third.wouldRefuse())
                .as("0.8 held + 0.4 exceeds the configured 1.00")
                .isEqualTo("budget:key");
        assertThat(third.costVerdict()).isEqualTo(RuleCostVerdict.REFUSE);
    }

    @Test
    @DisplayName("A RULE NAMING A MODEL does not govern traffic to a different model - and a request with NO resolved model is not governed by it at all")
    void modelQualifiedRuleGovernsOnlyItsModel() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelRule("m-expensive", "2")));
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(100, 10_000);

        // a DIFFERENT model: the rule does not match, five requests sail through
        for (int i = 0; i < 5; i++) {
            assertThat(engine.attempt(bundle, orgPath, 0, null, "m-cheap").wouldRefuse()).isNull();
        }
        // NO resolved model (a RouteSet flow): the absent-attribute ruling - the rule does not match
        assertThat(engine.attempt(bundle, orgPath, 0, null, null).wouldRefuse()).isNull();

        // THE NAMED model: governed at the rule's number
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-expensive").wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-expensive").wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-expensive").wouldRefuse())
                .as("the third request to the named model exceeds its cap of two")
                .isEqualTo("rpm:org");
    }

    @Test
    @DisplayName("A QUALIFIED AND AN UNQUALIFIED RULE BOTH APPLY - different identities stack, and the tighter binds")
    void qualifiedAndUnqualifiedRulesStack() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100"),   // the team's general cap
                modelRule("m-expensive", "2")));               // the tighter cap on one model
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-expensive").wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-expensive").wouldRefuse()).isNull();
        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null, "m-expensive");
        assertThat(third.wouldRefuse())
                .as("the tighter model cap binds while the general cap has plenty of room")
                .isEqualTo("rpm:org");

        // BOTH counters counted the two admitted requests - the rules stacked, neither replaced
        assertThat(used(orgRuleKey(orgId, Derivation.limitRuleId("org", "rpm", orgId)), 100))
                .as("the general counter counted every attempt to the model too").isEqualTo(2);
        // and traffic to another model still draws the general cap only
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-cheap").wouldRefuse()).isNull();
        assertThat(used(orgRuleKey(orgId, Derivation.limitRuleId("org", "rpm", orgId)), 100))
                .isEqualTo(3);
    }

    @Test
    @DisplayName("EACH PERSON GETS THEIR OWN: one rule, one counter per person - one person exhausting theirs affects nobody, and a latecomer starts full")
    void onePersonExhaustingTheirBudgetDoesNotAffectAnother() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                perPersonRule(orgScope, "per-person-", "2")));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        UUID personA = UUID.randomUUID();
        UUID personB = UUID.randomUUID();

        assertThat(engine.attempt(personBundle(personA), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(personBundle(personA), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(personBundle(personA), orgPath, 0, null).wouldRefuse())
                .as("person A exhausts THEIR budget at the rule's number")
                .isEqualTo("rpm:user");

        assertThat(engine.attempt(personBundle(personB), orgPath, 0, null).wouldRefuse())
                .as("person B is untouched by A's exhaustion - the mutation counting by scope "
                        + "instead of principal must redden this")
                .isNull();

        // a person who did not exist when the rule was written: their counter appears on first
        // contact, at the SAME budget, with no rule change - and runs out at the same number
        UUID latecomer = UUID.randomUUID();
        assertThat(engine.attempt(personBundle(latecomer), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(personBundle(latecomer), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(personBundle(latecomer), orgPath, 0, null).wouldRefuse())
                .as("the latecomer's own counter, the rule's own number")
                .isEqualTo("rpm:user");

        // the partition is REAL in the store: one key per person under ONE rule id
        String ruleKey = orgRuleKey(orgId, UUID.nameUUIDFromBytes(("per-person-" + orgId).getBytes()));
        assertThat(usedQualified(ruleKey, "principal=" + personA, 2)).isEqualTo(2);
        assertThat(usedQualified(ruleKey, "principal=" + personB, 2)).isEqualTo(1);
        assertThat(usedQualified(ruleKey, "principal=" + latecomer, 2)).isEqualTo(2);
    }

    @Test
    @DisplayName("THE DESIGN'S OWN EXAMPLE: per-person at two scopes composes to ONE counter and the tighter binds - Health's people get three hundred")
    void perPersonRulesAtTwoScopesComposeToOneCounter() {
        UUID appId = UUID.randomUUID();
        UUID appScope = Derivation.appScopeId(appId);
        ScopePath fullPath = ScopePathShadow.derive(appId, orgId).path();
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                perPersonRule(orgScope, "apple-per-person-", "5")));    // Apple: the wider number
        when(snapshot.rulesAt(appScope)).thenReturn(List.of(
                perPersonRule(appScope, "health-per-person-", "2")));   // Health: the tighter one
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        UUID person = UUID.randomUUID();
        IdentityBundle bundle = TestBundles.bundle(keyId, true, orgId, appId, person,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());

        assertThat(engine.attempt(bundle, fullPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, fullPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, fullPath, 0, null).wouldRefuse())
                .as("the tighter of the two composed rules binds")
                .isEqualTo("rpm:user");

        // COMPOSED, not stacked: the person's spend lives on ONE counter - the tighter rule's -
        // and the wider rule's key was never created. The mutation adding scope to the count-by
        // makes the resolved values differ, stacks them, and must redden this.
        String healthKey = orgRuleKey(orgId, UUID.nameUUIDFromBytes(("health-per-person-" + orgId).getBytes()));
        String appleKey = orgRuleKey(orgId, UUID.nameUUIDFromBytes(("apple-per-person-" + orgId).getBytes()));
        assertThat(usedQualified(healthKey, "principal=" + person, 2))
                .as("one counter, the tighter rule's").isEqualTo(2);
        assertThat(usedQualified(appleKey, "principal=" + person, 5))
                .as("the wider rule's counter does not exist").isEqualTo(-1);
    }

    @Test
    @DisplayName("THE SOFT TIER, WORKED: warn at 2 and block at 4 - both count, the warn fires and the request proceeds, the block refuses at ITS number")
    void warnAtALowerNumberAndBlockAtAHigherBothStand() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "4"), warnRule("2")));
        // frozen clock: zero refill, so the warn counter's negative excursion is EXACT
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);

        LimitRuleEngine.Count first = engine.attempt(bundle, orgPath, 0, null);
        assertThat(first.wouldRefuse()).isNull();
        assertThat(first.rpmRemaining())
                .as("the remaining is the BLOCK's number - the warn's tighter 1 must not appear, "
                        + "or a binding number becomes ambiguous")
                .isEqualTo(3);
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(warnedCount()).as("inside its number, the warn is silent").isEqualTo(0);

        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null);
        assertThat(third.wouldRefuse())
                .as("past the warn's 2: counted, warned, ADMITTED").isNull();
        assertThat(warnedCount()).as("the warn fired").isEqualTo(1);
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();

        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse())
                .as("the block refuses at ITS number, the higher one")
                .isEqualTo("rpm:org");

        // BOTH counted the four admitted requests - the warn counter past its number, truthfully
        assertThat(used(orgRuleKey(orgId, Derivation.limitRuleId("org", "rpm", orgId)), 4))
                .isEqualTo(4);
        assertThat(used(orgRuleKey(orgId, UUID.nameUUIDFromBytes(("warn-rule-" + orgId).getBytes())), 2))
                .as("the warn counter kept counting past 2").isEqualTo(4);
    }

    @Test
    @DisplayName("A WARN RULE ALONE NEVER REFUSES, however far past its number - and its number never reaches the remaining")
    void aWarnRuleAloneNeverRefuses() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(warnRule("2")));
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(100, 10_000);

        for (int i = 0; i < 10; i++) {
            LimitRuleEngine.Count count = engine.attempt(bundle, orgPath, 0, null);
            assertThat(count.wouldRefuse())
                    .as("request %d: a warn never gates - the mutation that lets it must redden "
                            + "this", i + 1)
                    .isNull();
            assertThat(count.rpmRemaining())
                    .as("no gating rule spoke: the remaining stays suppressed")
                    .isEqualTo(Long.MAX_VALUE);
        }
        assertThat(warnedCount()).as("fired on every request past the number").isEqualTo(8);
    }

    @Test
    @DisplayName("A THROTTLED REQUEST WAITS, THEN SUCCEEDS: the wait is the counter's own arithmetic, the hold's re-attempt admits")
    void throttledRequestWaitsThenSucceeds() {
        props.setRpmWindowMillis(600);   // cap 2 over 600ms: one token refills in exactly 300ms
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(throttleRule("throttle-", "2")));
        long[] now = {MID_MONTH.toEpochMilli()};
        List<Long> held = new java.util.ArrayList<>();
        LimitRuleEngine engine = engineWithHold(steppingClock(now),
                h -> { held.add(h); now[0] += h; });
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();

        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null);
        assertThat(third.holdPending()).as("the counter is empty: a wait, not a refusal").isTrue();
        assertThat(third.wouldRefuse()).isNull();

        engine.settleHold(third);
        assertThat(held).as("the DERIVED wait, exact: one token at 2-per-600ms is 300ms - "
                + "arithmetic, not configuration").containsExactly(300L);
        assertThat(third.wouldRefuse())
                .as("after the wait's worth of refill, the fresh re-attempt admits").isNull();
        assertThat(third.holdPending()).isFalse();
        assertThat(meters.counter(LimitRuleEngine.THROTTLED, "metric", "rpm", "level", "org")
                .count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("ROOM TAKEN DURING THE HOLD IS A REFUSAL: the re-attempt decides, never the first attempt's assumption - one hold, no loop")
    void roomTakenDuringTheHoldIsRefusedByTheReattempt() {
        props.setRpmWindowMillis(600);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(throttleRule("throttle-", "2")));
        long[] now = {MID_MONTH.toEpochMilli()};
        LimitRuleEngine thief = engineWithHold(steppingClock(now), h -> { });
        IdentityBundle bundle = bundle(100, 10_000);
        LimitRuleEngine engine = engineWithHold(steppingClock(now), h -> {
            now[0] += h;   // the hold elapses, the token refills...
            assertThat(thief.attempt(bundle, orgPath, 0, null).wouldRefuse())
                    .as("...and a competing request takes it during the hold").isNull();
        });

        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();

        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null);
        assertThat(third.holdPending()).isTrue();
        engine.settleHold(third);

        assertThat(third.wouldRefuse())
                .as("the room the first attempt was promised is gone, and the re-attempt is "
                        + "what decides - the reserve-then-resume mutation must redden this")
                .isEqualTo("rpm:org");
        assertThat(third.retryAfterMillis())
                .as("the refusal carries the NEW derived wait").isEqualTo(300);
    }

    @Test
    @DisplayName("A WAIT PAST THE BOUND REFUSES WITHOUT HOLDING - and the retry hint is the derived wait, never the bound")
    void waitPastTheBoundRefusesWithTheDerivedHint() {
        props.setRpmWindowMillis(600);            // derived wait for one token: 300ms
        props.setThrottleMaxHoldMillis(100);      // the platform bound, tighter than the wait
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(throttleRule("throttle-", "2")));
        long[] now = {MID_MONTH.toEpochMilli()};
        List<Long> held = new java.util.ArrayList<>();
        LimitRuleEngine engine = engineWithHold(steppingClock(now),
                h -> { held.add(h); now[0] += h; });
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null);
        engine.settleHold(third);

        assertThat(held).as("past the bound the gateway does not hold at all - the "
                + "dropped-bound mutation must redden this").isEmpty();
        assertThat(third.wouldRefuse()).isEqualTo("rpm:org");
        assertThat(third.retryAfterMillis())
                .as("the caller learns the REAL number (300), never the bound (100)")
                .isEqualTo(300);
    }

    @Test
    @DisplayName("A THROTTLE COUNTER LACKING ROOM DOES NOT FAIL A BLOCK COUNTER'S RESERVATION - and the wait attempt reserves NOTHING")
    void throttleLackingRoomDoesNotFailABlockCountersReservation() {
        props.setRpmWindowMillis(600);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                throttleRule("throttle-", "2"),
                orgRule("tpm", LimitAmount.TOKENS, "1000")));   // BLOCK, frozen window: exact counts
        long[] now = {MID_MONTH.toEpochMilli()};
        LimitRuleEngine engine = engineWithHold(steppingClock(now), h -> now[0] += h);
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, orgPath, 10, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 10, null).wouldRefuse()).isNull();

        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 10, null);
        assertThat(third.wouldRefuse())
                .as("the block counter has plenty of room: a short throttle is a WAIT, "
                        + "never a refusal").isNull();
        assertThat(third.holdPending()).isTrue();
        engine.settleHold(third);
        assertThat(third.wouldRefuse()).isNull();

        // ALL-OR-NOTHING ACROSS THE WAIT: the first (waiting) attempt applied nothing, so the
        // block counter holds exactly three reservations - a first-attempt reserve would show 40
        assertThat(used(orgRuleKey(orgId, Derivation.limitRuleId("org", "tpm", orgId)), 1_000))
                .isEqualTo(30);
    }

    @Test
    @DisplayName("DEGRADE CROSSED: the attempt reports the rule's named target and reserves NOTHING - and on re-entry the spent rule counts on but fires never")
    void degradeCrossedReportsItsTargetAndTheSpentRuleCountsOn() {
        LimitRule rule = degradeRule("degrade-", Map.of(), "2", "m-economy");
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(rule));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);
        String key = orgRuleKey(orgId, rule.id());

        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();

        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null);
        assertThat(third.degradePending()).as("crossed: a substitution, not a refusal").isTrue();
        assertThat(third.wouldRefuse()).isNull();
        assertThat(third.degradeTo()).isEqualTo("m-economy");
        assertThat(third.degradeRuleId()).isEqualTo(rule.id());
        assertThat(used(key, 2))
                .as("NOTHING reserved on the degrade outcome - the substitute's re-entry does "
                        + "its own fresh reservation").isEqualTo(2);

        // the re-entered attempt: the spent rule rides count-only - it counts on (the
        // substitute's traffic still accrues to the budget that redirected it), it fires never
        LimitRuleEngine.Count reentry = engine.attempt(bundle, orgPath, 0, null,
                "m-economy", rule.id());
        assertThat(reentry.wouldRefuse()).isNull();
        assertThat(reentry.degradePending()).isFalse();
        assertThat(used(key, 2)).as("counted past its number, truthfully").isEqualTo(3);
        assertThat(meters.counter(LimitRuleEngine.DEGRADED, "metric", "rpm", "level", "org")
                .count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("BLOCK OUTRANKS DEGRADE: a crossed block alongside a crossed degrade refuses - degrade cannot rescue a blocked request")
    void blockOutranksDegrade() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                degradeRule("degrade-", Map.of(), "2", "m-economy"),
                orgRule("rpm", LimitAmount.REQUESTS, "2")));   // BLOCK at the same number
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();

        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null);
        assertThat(third.wouldRefuse())
                .as("both crossed: the refusal stands - the degrade-outranks-block mutation "
                        + "must redden this").isEqualTo("rpm:org");
        assertThat(third.degradePending()).isFalse();
    }

    @Test
    @DisplayName("A SECOND-HOP DEGRADE REFUSES: the hop is spent, so a crossed degrade on the substitute is the harder consequence - disclosed")
    void secondHopDegradeRefuses() {
        LimitRule big = degradeRule("degrade-big-",
                Map.of(LimitAttribute.MODEL, "m-big"), "2", "m-economy");
        LimitRule economy = degradeRule("degrade-economy-",
                Map.of(LimitAttribute.MODEL, "m-economy"), "1", "m-third");
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(big, economy));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);

        // drain the economy rule's counter, then cross the big rule
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-economy").wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-big").wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null, "m-big").wouldRefuse()).isNull();
        LimitRuleEngine.Count crossed = engine.attempt(bundle, orgPath, 0, null, "m-big");
        assertThat(crossed.degradePending()).isTrue();
        assertThat(crossed.degradeTo()).isEqualTo("m-economy");

        // the re-entry: the substitute's OWN degrade rule is crossed and the hop is spent
        LimitRuleEngine.Count reentry = engine.attempt(bundle, orgPath, 0, null,
                "m-economy", big.id());
        assertThat(reentry.degradePending()).as("never a second substitution").isFalse();
        assertThat(reentry.wouldRefuse())
                .as("refused rather than served past a crossed number").isEqualTo("rpm:org");
        assertThat(reentry.degradeExhausted()).as("the disclosure's why").isTrue();
    }

    @Test
    @DisplayName("A SESSION CROSSING ITS BUDGET IS HALTED: the crossing refuses, and the halt outlives it - a later request refuses under EVERY budget")
    void sessionCrossingItsBudgetIsHalted() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                haltRule("2", java.time.Duration.ofMinutes(10))));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(engine.attempt(bundle, orgPath, 0, null, null, null, "s-agent").wouldRefuse()).isNull();
        assertThat(engine.attempt(bundle, orgPath, 0, null, null, null, "s-agent").wouldRefuse()).isNull();

        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, null, null, null, "s-agent");
        assertThat(third.wouldRefuse())
                .as("the session's own budget refuses at its number").isEqualTo("rpm:session");
        assertThat(third.retryAfterMillis())
                .as("the crossing's hint: the FULL halt just written").isEqualTo(600_000);

        // THE HALT OUTLIVES ITS REQUEST: with no rules at all - under every budget - the
        // marker alone refuses, and the hint is the REMAINING halt
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of());
        LimitRuleEngine.Count fourth = engine.attempt(bundle, orgPath, 0, null, null, null, "s-agent");
        assertThat(fourth.wouldRefuse())
                .as("the persisted refusal bites first - the do-not-persist mutation must "
                        + "redden this").isEqualTo("session:key");
        assertThat(fourth.retryAfterMillis()).isGreaterThan(0).isLessThanOrEqualTo(600_000);
        assertThat(meters.counter(LimitRuleEngine.SESSION_HALTED, "metric", "rpm",
                "level", "session").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("gb2: A PRICE-LEVEL PROBE that crosses a RATE halt rule halts the session - a cheaper level cannot change a rate crossing, so it is the request's verdict")
    void aPriceLevelProbeCrossingARateHaltRuleHaltsTheSession() {
        // Replaces gb1's aPriceLevelProbeCrossingAHaltRuleWritesNoHalt, which asserted NO halt for this rpm crossing and so
        // certified the defect (review finding 1, 12 Nov 2026).
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(haltRule("1", java.time.Duration.ofMinutes(10))));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);
        assertThat(engine.attempt(bundle, orgPath, 0, null, null, null, "s-probe").wouldRefuse()).isNull();

        LimitRuleEngine.Count probe = engine.attemptPriceLevel(bundle, orgPath, 0, null, null, "s-probe", true);
        assertThat(probe.wouldRefuse()).as("the probe crosses the rule's number").isEqualTo("rpm:session");
        assertThat(probe.retryAfterMillis()).as("its hint is the full halt").isEqualTo(600_000L);
        assertThat(meters.counter(LimitRuleEngine.SESSION_HALTED, "metric", "rpm", "level", "session").count())
                .isEqualTo(1.0);
        assertThat(meters.counter(LimitRuleEngine.WOULD_REFUSE, "metric", "rpm", "level", "session").count())
                .as("the request's own refusal").isEqualTo(1.0);
        assertThat(meters.counter(LimitRuleEngine.PRICE_LEVEL_REFUSED, "metric", "rpm", "level", "session").count())
                .isZero();
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of());
        assertThat(engine.attempt(bundle, orgPath, 0, null, null, null, "s-probe").wouldRefuse())
                .as("the halt outlives the crossing, exactly as attempt() halts").isEqualTo("session:key");
        assertThat(engine.attempt(bundle, orgPath, 0, null, null, null, "s-other").wouldRefuse())
                .as("another session of the same caller proceeds").isNull();
    }

    @Test
    @DisplayName("gb1/gb2: A PRICE-LEVEL PROBE refused by a COST halt rule writes no halt - a cheaper level may fit; a FINAL level that crosses halts as before")
    void aPriceLevelProbeCrossingACostHaltRuleWritesNoHalt() {
        LimitWindow daily = calendarWindow(LimitWindow.Unit.DAY, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(new LimitRule(Derivation.limitRuleId("org", "budget", orgId),
                orgScope, Map.of(), List.of(), LimitAmount.COST, new BigDecimal("1"), daily,
                LimitAction.HALT_SESSION, LimitAttribute.SESSION, java.time.Duration.ofMinutes(10))));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = budgetBundle();

        LimitRuleEngine.Count probe = engine.attemptPriceLevel(bundle, orgPath, 0, new BigDecimal("5"), null, "s-cost", true);
        assertThat(probe.wouldRefuse()).as("the dear level crosses the budget").isEqualTo("budget:org");
        assertThat(meters.counter(LimitRuleEngine.PRICE_LEVEL_REFUSED, "metric", "budget", "level", "org").count())
                .isEqualTo(1.0);
        assertThat(meters.counter(LimitRuleEngine.SESSION_HALTED, "metric", "budget", "level", "org").count())
                .as("a probe's money refusal halts nothing").isZero();

        LimitRuleEngine.Count cheap = engine.attemptPriceLevel(bundle, orgPath, 0, new BigDecimal("0.5"), null, "s-cost",
                false);
        assertThat(cheap.wouldRefuse()).as("the session was not halted: the cheaper level reserves").isNull();
        assertThat(cheap.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);

        LimitRuleEngine.Count last = engine.attemptPriceLevel(bundle, orgPath, 0, new BigDecimal("5"), null, "s-cost",
                false);
        assertThat(last.wouldRefuse()).as("a FINAL level that crosses is the request's refusal").isEqualTo("budget:org");
        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.01"), null, null, "s-cost").wouldRefuse())
                .as("and it halts as attempt() does").isEqualTo("session:key");
    }

    @Test
    @DisplayName("A DIFFERENT CALLER SENDING THE SAME SESSION VALUE IS UNAFFECTED - and the same caller's other sessions proceed")
    void differentCallerSameSessionValueIsUnaffected() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                haltRule("2", java.time.Duration.ofMinutes(10))));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle caller = bundle(100, 10_000);
        for (int i = 0; i < 3; i++) {
            engine.attempt(caller, orgPath, 0, null, null, null, "s-shared");   // 3rd halts s-shared
        }

        // callers CHOOSE their session values: a stranger picking the same one must not
        // inherit the halt - the marker is credential-scoped, and the mutation dropping the
        // credential from its key must redden this
        IdentityBundle stranger = TestBundles.bundle(UUID.randomUUID(), true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, new Limits(null), List.of());
        assertThat(engine.attempt(stranger, orgPath, 0, null, null, null, "s-shared").wouldRefuse())
                .as("same session value, different credential: unaffected").isNull();

        // and the halted caller's OTHER sessions proceed - the halt is per session, not per key
        assertThat(engine.attempt(caller, orgPath, 0, null, null, null, "s-other").wouldRefuse())
                .as("a different session of the same caller proceeds").isNull();
    }

    @Test
    @DisplayName("THE HALT EXPIRES after the rule's duration - required at construction, so every halt has an end")
    void haltExpiresAfterTheRulesDuration() throws InterruptedException {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                haltRule("2", java.time.Duration.ofMillis(200))));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);
        for (int i = 0; i < 3; i++) {
            engine.attempt(bundle, orgPath, 0, null, null, null, "s-brief");   // halted for 200ms
        }
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of());
        assertThat(engine.attempt(bundle, orgPath, 0, null, null, null, "s-brief").wouldRefuse())
                .as("inside the duration the halt stands").isEqualTo("session:key");

        Thread.sleep(600);   // comfortably past the marker's real-time TTL
        assertThat(engine.attempt(bundle, orgPath, 0, null, null, null, "s-brief").wouldRefuse())
                .as("the halt ended when the rule said it would").isNull();
    }

    @Test
    @DisplayName("NO SESSION HEADER, NO SESSION GOVERNANCE: the absent-attribute ruling holds - session rules skip sessionless traffic")
    void noSessionHeaderIsNotGovernedBySessionRules() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                haltRule("2", java.time.Duration.ofMinutes(10))));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        IdentityBundle bundle = bundle(100, 10_000);

        for (int i = 0; i < 5; i++) {
            assertThat(engine.attempt(bundle, orgPath, 0, null).wouldRefuse())
                    .as("request %d: count_by names an attribute this request does not carry - "
                            + "the rule is skipped, no invented bucket", i + 1)
                    .isNull();
        }
    }

    @Test
    @DisplayName("cost, measured: one full engine cycle against local Redis (printed, not asserted)")
    void costMeasured() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "1000000"),
                orgRule("tpm", LimitAmount.TOKENS, "100000000")));
        LimitRuleEngine engine = engine(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(1_000_000, 100_000_000);

        int iterations = 200;
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            LimitRuleEngine.Count count = engine.attempt(bundle, orgPath, 500, null);
            count.reconcile(700, null);
        }
        long perOpMicros = (System.nanoTime() - start) / iterations / 1_000;
        System.out.println("[limits-engine cost] full cycle (atomic attempt-reserve + reconcile, "
                + "2 counters): ~" + perOpMicros + " us per request");
        assertThat(perOpMicros).as("sanity ceiling only - not a benchmark").isLessThan(50_000);
    }

    // ── reconcile failures that are not interrupts (17 September): what they leave behind, and that nothing retries ──

    @Test
    @DisplayName("A RECONCILE THAT FAILS OUTRIGHT keeps the reservation charged, counts once, logs, and is never retried")
    void aFailedReconcileKeepsTheReservationAndIsNotRetried() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        executor = spy(executor);   // reservations go through the real executor; the failure is injected afterwards
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(count.wouldRefuse()).isNull();
        assertThat(plainValue(costRuleKey(monthly))).as("the estimate is charged up front").isEqualTo(900_000);

        doThrow(new org.springframework.data.redis.RedisSystemException("store refused the adjustment", new RuntimeException()))
                .when(executor).evalLong(any(), any(), any(String[].class));
        count.reconcile(0, new BigDecimal("0.1"));   // the truth was a tenth of the estimate

        assertThat(plainValue(costRuleKey(monthly)))
                .as("the reservation stays at the ESTIMATE: nothing corrected it, nothing refunded it").isEqualTo(900_000);
        assertThat(meters.counter(LimitRuleEngine.ERRORS, "stage", "reconcile").count()).isEqualTo(1.0);

        count.reconcile(0, new BigDecimal("0.1"));   // a second exit through the same request
        assertThat(meters.counter(LimitRuleEngine.ERRORS, "stage", "reconcile").count())
                .as("the once-guard held: no retry, no second failure").isEqualTo(1.0);
        assertThat(plainValue(costRuleKey(monthly))).isEqualTo(900_000);
    }

    @Test
    @DisplayName("AN UNCERTAIN ACKNOWLEDGEMENT (the adjustment ran, the reply was lost) is applied exactly once - a retry would double it")
    void anUncertainAcknowledgementIsAppliedOnceAndNotRetried() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        executor = spy(executor);
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(plainValue(costRuleKey(monthly))).isEqualTo(900_000);

        doAnswer(invocation -> {
            invocation.callRealMethod();   // the Lua ran and the counter moved
            throw new org.springframework.data.redis.RedisSystemException("reply lost", new RuntimeException());
        }).when(executor).evalLong(any(), any(), any(String[].class));
        count.reconcile(0, new BigDecimal("0.1"));

        assertThat(plainValue(costRuleKey(monthly)))
                .as("the store holds the TRUTH although the engine counted a failure").isEqualTo(100_000);
        assertThat(meters.counter(LimitRuleEngine.ERRORS, "stage", "reconcile").count()).isEqualTo(1.0);
        count.reconcile(0, new BigDecimal("0.1"));
        assertThat(plainValue(costRuleKey(monthly)))
                .as("no blind retry: a retry here would subtract the delta a second time").isEqualTo(100_000);
    }

    // ── Slice S2 (flag): the manifest describes what admission ACTUALLY did, on every path ──

    /** A recording double: nothing touches a database; the order and content of the calls are the assertion. */
    static class RecordingManifest extends ReservationManifest {
        final List<String> calls = new ArrayList<>();
        final boolean on;
        RecordingManifest(boolean on) { super(new SimpleMeterRegistry()); this.on = on; }
        @Override public boolean enabled() { return on; }
        @Override public List<java.util.UUID> prepare(java.util.UUID requestId, String tag, List<Entry> entries) {
            calls.add("prepare:" + entries.size() + ":" + entries.get(0).reservedMicros());
            if (failPrepare) throw new org.springframework.jdbc.CannotGetJdbcConnectionException("database unavailable");
            return entries.stream().map(Entry::counterReservationId).toList();
        }
        @Override public void transition(List<java.util.UUID> ids, Transition to, long generation) {
            calls.add("transition:" + to + ":g" + generation);
            if (failAdmitted && to == Transition.ADMITTED) throw new org.springframework.dao.DataAccessResourceFailureException("connection refused");
        }
        @Override public void releaseOutcome(List<java.util.UUID> ids, String outcome) {
            calls.add("release_outcome:" + outcome);
        }
        /** Slice S3: the durable ADMITTED write fails after the Redis reservation succeeded. */
        boolean failAdmitted;
        /** v1 gate 4 Q04.12: the PREPARE write fails - the database is down - before anything is reserved. */
        boolean failPrepare;
    }

    /** Slice S3: the manifest needs the request's identity (its settlement's event id); bound here as the servlet
     *  filter binds it, on the calling thread, for the manifest tests. */
    private static java.util.UUID bindRequestIdentity() {
        java.util.UUID requestId = java.util.UUID.randomUUID();
        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(dev.pointsman.gateway.observability.RequestCorrelationFilter.GATEWAY_REQUEST_ID, requestId);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        return requestId;
    }

    @org.junit.jupiter.api.AfterEach
    void unbindRequestIdentity() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    private LimitRuleEngine engineWith(RecordingManifest manifest) {
        bindRequestIdentity();
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        engine.setReservationManifest(manifest);
        return engine;
    }

    private void monthlyBudgetOfOne() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", calendarWindow(LimitWindow.Unit.MONTH, 1))));
    }

    @Test
    void withTheFlagOffTheManifestIsNeverCalled() {
        monthlyBudgetOfOne();
        RecordingManifest off = new RecordingManifest(false);
        LimitRuleEngine.Count count = engineWith(off).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(count.wouldRefuse()).isNull();
        count.reconcile(0, new BigDecimal("0.000035"));
        assertThat(off.calls).isEmpty();
    }

    @Test
    void aServedRequestIsPreparedAdmittedBeforeAnyDispatchAndItsSettlementRecordCarriesTheReservation() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(count.wouldRefuse()).isNull();
        assertThat(on.calls).containsExactly("prepare:1:900000", "transition:ADMITTED:g1");
        assertThat(count.settlementReservation()).as("nothing to settle before the adjustment ran").isNotNull();
        count.reconcile(0, new BigDecimal("0.000035"));
        assertThat(on.calls).as("slice S3: the engine no longer settles; the recorder's journaled record does").hasSize(2);
        dev.pointsman.gateway.tenancy.SettlementReservation s = count.settlementReservation();
        assertThat(s.generation).as("the generation the reserve was made in").isEqualTo(1);
        assertThat(s.counters).hasSize(1);
        assertThat(s.counters.get(0).reservedMicros).isEqualTo(900_000);
        assertThat(s.counters.get(0).generation).isEqualTo(1);
        assertThat(s.counters.get(0).legacyAdjustment).as("the Redis adjustment ran before the record and says so").isEqualTo("APPLIED");
    }

    @Test
    void aReservationWhoseAdmittedRecordFailsIsRefusedBeforeDispatchAndReturnedWithoutAManufacturedRelease() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        on.failAdmitted = true;
        LimitRuleEngine engine = engineWith(on);
        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(count.wouldRefuse()).as("Redis admitted it").isNull();
        assertThat(count.unrecorded()).isEqualTo("DataAccessResourceFailureException");
        assertThat(count.costVerdict()).as("the gate refuses on this before any dispatch (UnrecordedAdmissionGateTest)")
                .isEqualTo(RuleCostVerdict.UNRECORDED);
        assertThat(count.settlementReservation()).as("nothing a settlement could settle").isNull();
        assertThat(on.calls).containsExactly("prepare:1:900000", "transition:ADMITTED:g1");
        // The refund seam returns the reservation to the counter (a REAL refund: the next 0.9 fits the 1.0 budget
        // again) and manufactures no RELEASED row: the rows stay PREPARED for recovery.
        count.release();
        assertThat(on.calls).hasSize(2);
        on.failAdmitted = false;
        assertThat(engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9")).wouldRefuse())
                .as("the counter holds nothing of the refused reservation").isNull();
    }

    @Test
    void aRefusedReserveIsRecordedRefusedAndItsCleanupManufacturesNoRefund() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("1.5"));   // over the 1.0 budget
        assertThat(count.wouldRefuse()).isEqualTo("budget:org");
        assertThat(on.calls).containsExactly("prepare:1:1500000", "transition:REFUSED:g1");
        count.release();   // RequestAdmission.refund on the refusal path
        assertThat(on.calls).as("a refused reservation gets no charge, no RELEASED, no OWED refund").hasSize(2);
        assertThat(count.settlementReservation()).isNull();
    }

    @Test
    void aGenuinePreDispatchReleaseIsRecordedReleasedNotSettledAtZero() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        count.release();   // a refusal downstream of admission, before any provider was reached
        assertThat(on.calls).as("the release's intent before the counter moves, its outcome after").containsExactly(
                "prepare:1:900000", "transition:ADMITTED:g1", "transition:RELEASED:g1", "release_outcome:released");
        count.reconcile(0, new BigDecimal("0.000035"));
        assertThat(on.calls).as("the once-flag: a later exit does nothing").hasSize(4);
        assertThat(count.settlementReservation()).as("a released reservation is not settled by any record").isNull();
    }

    @Test
    void aCacheHitSettlesTheAdmittedReservationAtZero() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        count.reconcile(0, BigDecimal.ZERO);   // Admission.settle(ExecutionResult.cache(...)): served, cost 0
        assertThat(on.calls).containsExactly("prepare:1:900000", "transition:ADMITTED:g1");
        assertThat(count.settlementReservation()).as("the hit's zero-cost row settles the ADMITTED rows at zero").isNotNull();
        assertThat(count.settlementReservation().counters.get(0).legacyAdjustment).isEqualTo("APPLIED");
    }

    @Test
    void aThrottleHoldIsRefusedThenTheFreshReserveIsAdmittedBeforeAnyDispatch() {
        props.setRpmWindowMillis(600);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(throttleRule("throttle-", "2"),
                orgCostRule("100", calendarWindow(LimitWindow.Unit.MONTH, 1))));
        long[] now = {MID_MONTH.toEpochMilli()};
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine engine = engineWithHold(steppingClock(now), h -> now[0] += h);
        engine.setReservationManifest(on);
        bindRequestIdentity();
        IdentityBundle bundle = budgetBundle();
        // Three REQUESTS, each with its own identity as the servlet filter gives it: the reservation marker (design 6a,
        // R2) is per request, so one identity reused across requests would read the second as already resolved.
        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1")).wouldRefuse()).isNull();
        bindRequestIdentity();
        assertThat(engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1")).wouldRefuse()).isNull();
        bindRequestIdentity();
        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1"));
        assertThat(third.holdPending()).isTrue();
        assertThat(on.calls).as("the hold wrote nothing: REFUSED for now").endsWith("transition:REFUSED:g1");
        engine.settleHold(third);
        assertThat(third.wouldRefuse()).isNull();
        assertThat(on.calls).as("the fresh reserve is ADMITTED, recorded before the caller can dispatch").endsWith("transition:ADMITTED:g1");
        third.reconcile(0, new BigDecimal("0.000035"));
        assertThat(on.calls).endsWith("transition:ADMITTED:g1");
        assertThat(third.settlementReservation()).isNotNull();
    }

    @Test
    void aDegradeCrossingReservesNothingAndIsRecordedRefusedForThatCount() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(degradeRule("degrade-", Map.of(), "2", "m-economy"),
                orgCostRule("100", calendarWindow(LimitWindow.Unit.MONTH, 1))));
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine engine = engineWith(on);
        IdentityBundle bundle = budgetBundle();
        // Three requests, three identities (the reservation marker is per request; see the throttle test above).
        engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1"));
        bindRequestIdentity();
        engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1"));
        bindRequestIdentity();
        LimitRuleEngine.Count third = engine.attempt(bundle, orgPath, 0, new BigDecimal("0.1"));
        assertThat(third.degradePending()).isTrue();
        assertThat(on.calls).as("the crossed count reserved nothing; the re-entry is a new count with its own rows").endsWith("transition:REFUSED:g1");
        third.release();
        assertThat(on.calls.get(on.calls.size() - 1)).isEqualTo("transition:REFUSED:g1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void anAmbiguousReserveOutcomeIsRecordedUnknownAndNeverSettled() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        dev.pointsman.gateway.redis.RedisScriptExecutor broken = org.mockito.Mockito.spy(executor);
        org.mockito.Mockito.doThrow(new IllegalStateException("connection reset before the reply")).when(broken)
                .evalLongs(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(String[].class));
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(broken, java.time.Clock.systemUTC())), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(broken);
        LimitRuleEngine engine = new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC), new PlatformCeilingRules(props), noDefaultKey(), trust);
        engine.setReservationManifest(on);
        bindRequestIdentity();
        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(count.storeErrored()).isTrue();
        assertThat(on.calls).containsExactly("prepare:1:900000", "transition:UNKNOWN:g1");
        count.reconcile(0, new BigDecimal("0.000035"));
        count.release();
        assertThat(on.calls).as("an UNKNOWN reservation is neither settled nor released by the engine: recovery resolves it").hasSize(2);
        assertThat(count.settlementReservation()).isNull();
    }

    /**
     * v1 qualification gate 4 (Q04.01, 25 September 2026): a reserve the OPEN BREAKER rejected never left the gateway, so
     * nothing can have applied - the rows are REFUSED, not UNKNOWN. Measured before: a 120 s counter pause at 50 RPS left
     * 3,878 rows UNKNOWN; from about 45 s into the outage they carried generation 0 (the tag's trust could not be read),
     * and every one the resolver reached ended {@code reserve_unresolved:generation_mismatch} - operator recovery for
     * reservations that were never made. The verdict is unchanged: the budget still fails closed.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aReserveTheOpenBreakerRejectedIsRefusedNotUnknown() {
        monthlyBudgetOfOne();
        // The tag is live before the outage, as in the drill: a first request through a healthy store activates it
        // (generation 1), then the counter store stops answering and the breaker opens.
        assertThat(engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC))
                .attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.1")).costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        long before = plainValue(costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1)));
        RecordingManifest on = new RecordingManifest(true);
        dev.pointsman.gateway.redis.RedisBreaker breaker = new dev.pointsman.gateway.redis.RedisBreaker(1, 600_000);
        try {
            breaker.call("trip", () -> { throw new org.springframework.dao.QueryTimeoutException("paused"); });
        } catch (RuntimeException expected) {
            // the one health failure that opens it
        }
        assertThat(breaker.state()).isEqualTo("open");
        dev.pointsman.gateway.redis.RedisScriptExecutor open = new dev.pointsman.gateway.redis.RedisScriptExecutor(factory, breaker);
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(open, java.time.Clock.systemUTC())), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(open);
        LimitRuleEngine engine = new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC), new PlatformCeilingRules(props), noDefaultKey(), trust);
        engine.setReservationManifest(on);
        bindRequestIdentity();

        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));

        assertThat(count.storeErrored()).as("the budget still fails closed: the store could not be asked").isTrue();
        assertThat(on.calls).containsExactly("prepare:1:900000", "transition:REFUSED:g1");
        assertThat(plainValue(costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1)))).as("nothing reached the store").isEqualTo(before);
        count.release();
        assertThat(on.calls).as("a refused reservation has nothing to settle or release").hasSize(2);
    }

    /**
     * v1 qualification gate 4 (Q04.12, 25 September 2026): with PostgreSQL down the manifest's PREPARE cannot be written,
     * so nothing may be reserved and the request is refused as UNRECORDED (503 accounting_unavailable, before any
     * dispatch). Measured before: the failure landed in the store-error catch, and every capped request was refused
     * "budget_unverifiable - the counter store is unavailable" while the counter store was up and the database was down.
     */
    @Test
    void aManifestThatCannotBePreparedRefusesUnrecordedAndReservesNothing() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        on.failPrepare = true;
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        engine.setReservationManifest(on);
        bindRequestIdentity();

        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));

        assertThat(count.costVerdict()).isEqualTo(RuleCostVerdict.UNRECORDED);
        assertThat(count.storeErrored()).as("the counter store was never asked; it is not the failure").isFalse();
        assertThat(on.calls).containsExactly("prepare:1:900000");
        assertThat(plainValue(costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1)))).as("nothing reserved").isEqualTo(-1);
        count.release();
        assertThat(on.calls).hasSize(1);
    }

    /** v1 qualification Q02.15 (24 September 2026): two gateway processes' engines on ONE counter store race for the last
     *  of a budget. The atomic all-or-nothing reserve admits exactly as many as fit and the counter never passes the cap. */
    @Test
    void twoEnginesRacingForTheLastBudgetNeverOverspend() throws Exception {
        monthlyBudgetOfOne();   // 1.0 = 1,000,000 micros
        LimitRuleEngine first = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        LimitRuleEngine second = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        // One request first, alone: it activates the tag, so the race below is a race of RESERVATIONS, not activations.
        assertThat(first.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.1")).costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        int attempts = 40;   // 40 more x 0.1 against the remaining 0.9: exactly 9 can fit
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<RuleCostVerdict>> verdicts = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            LimitRuleEngine engine = i % 2 == 0 ? first : second;
            verdicts.add(pool.submit(() -> {
                go.await();
                return engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.1")).costVerdict();
            }));
        }
        go.countDown();
        java.util.Map<RuleCostVerdict, Integer> tally = new java.util.EnumMap<>(RuleCostVerdict.class);
        for (java.util.concurrent.Future<RuleCostVerdict> f : verdicts) tally.merge(f.get(), 1, Integer::sum);
        pool.shutdown();
        assertThat(tally).as("exactly the number that fits is admitted; every other racer is refused").containsExactlyInAnyOrderEntriesOf(
                java.util.Map.of(RuleCostVerdict.ADMIT, 9, RuleCostVerdict.REFUSE, 31));
        assertThat(plainValue(costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1)))).as("never past the cap").isEqualTo(1_000_000);
    }

    // ── v1 qualification Q02.04 (24 September 2026): the reservation marker (design 6a, R2) ──

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("Q02.04 REPLY LOST AFTER THE RESERVE RAN: recorded UNKNOWN, and the marker proves exactly what was held")
    void aReserveWhoseReplyIsLostLeavesAMarkerThatProvesTheHold() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        dev.pointsman.gateway.redis.RedisScriptExecutor lossy = org.mockito.Mockito.spy(executor);
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.callRealMethod();   // the script ran on the server
            throw new org.springframework.dao.QueryTimeoutException("Redis command timed out");   // the reply never arrived
        }).when(lossy).evalLongs(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(String[].class));
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(lossy, java.time.Clock.systemUTC())), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(lossy);
        LimitRuleEngine engine = new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC), new PlatformCeilingRules(props), noDefaultKey(), trust);
        engine.setReservationManifest(on);
        java.util.UUID request = bindRequestIdentity();

        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));

        assertThat(count.storeErrored()).as("the gateway saw no answer").isTrue();
        assertThat(on.calls).containsExactly("prepare:1:900000", "transition:UNKNOWN:g1");
        String counterKey = costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1));
        assertThat(plainValue(counterKey)).as("server-side witness: the reserve applied").isEqualTo(900_000);
        String marker = LimitRuleEngine.reserveMarkerKey(orgTag(), request);
        assertThat(raw.opsForHash().entries(marker)).as("the marker records the hold, atomically with it")
                .containsEntry("state", "held").containsEntry("gen", "1").containsEntry("n", "1")
                .containsEntry("k1", counterKey).containsEntry("a1", "900000");
        assertThat(raw.getExpire(marker, java.util.concurrent.TimeUnit.MILLISECONDS))
                .isPositive().isLessThanOrEqualTo(LimitRuleEngine.DEFAULT_RESERVE_MARKER_TTL_MILLIS);
        count.release();
        assertThat(plainValue(counterKey)).as("the engine never guesses: an UNKNOWN reserve is not released here, the resolver"
                + " releases it once the ledger shows the request finished").isEqualTo(900_000);
    }

    @Test
    @DisplayName("Q02.04 a refused-after-admission release goes through the marker exactly once; repeats are harmless")
    void aReleaseGoesThroughTheMarkerExactlyOnce() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine engine = engineWith(on);
        java.util.UUID request = dev.pointsman.gateway.tenancy.RequestIdentity.current().requestId();
        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        String counterKey = costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1));
        assertThat(plainValue(counterKey)).isEqualTo(900_000);

        count.release();
        count.release();
        assertThat(plainValue(counterKey)).isZero();
        String marker = LimitRuleEngine.reserveMarkerKey(orgTag(), request);
        assertThat(raw.opsForHash().get(marker, "state")).isEqualTo("released");
        for (int repeat = 0; repeat < 2; repeat++) {
            String again = executor.evalString(executor.stringScript("lua/reservation_release.lua"),
                    List.of(marker, "{" + orgTag() + "}:budget:epoch", "{" + orgTag() + "}:budget:counters", counterKey),
                    "resolve", "1", "3600000");
            assertThat(again).isEqualTo("already_released");
        }
        assertThat(plainValue(counterKey)).as("given back once").isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("gate 2 pause drill: a release whose store call fails keeps its hold and its PENDING intent; no outcome is invented")
    void aReleaseWhoseStoreCallFailsLeavesItsIntentPending() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        dev.pointsman.gateway.redis.RedisScriptExecutor paused = org.mockito.Mockito.spy(executor);
        LimitRuleEngine engine = engineWithExecutor(on, paused);
        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        String counterKey = costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1));
        assertThat(plainValue(counterKey)).isEqualTo(900_000);
        org.mockito.Mockito.doThrow(new org.springframework.dao.QueryTimeoutException("Redis command timed out"))
                .when(paused).evalString(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(String[].class));

        count.release();

        assertThat(plainValue(counterKey)).as("the store never saw the release: the hold is still there").isEqualTo(900_000);
        assertThat(on.calls).as("the intent is durable; no outcome is recorded for a call that failed").containsExactly(
                "prepare:1:900000", "transition:ADMITTED:g1", "transition:RELEASED:g1");
        assertThat(raw.opsForHash().get(LimitRuleEngine.reserveMarkerKey(orgTag(),
                dev.pointsman.gateway.tenancy.RequestIdentity.current().requestId()), "state"))
                .as("the marker still proves the hold, for the resolver").isEqualTo("held");
    }

    @SuppressWarnings("unchecked")
    private LimitRuleEngine engineWithExecutor(RecordingManifest manifest, dev.pointsman.gateway.redis.RedisScriptExecutor ex) {
        bindRequestIdentity();
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(ex, java.time.Clock.systemUTC())), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(ex);
        LimitRuleEngine engine = new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC), new PlatformCeilingRules(props), noDefaultKey(), trust);
        engine.setReservationManifest(manifest);
        return engine;
    }

    @Test
    @DisplayName("Q02.14 a release the counter cannot cover is refused, nothing written, never clamped, and the tag is fenced")
    void aReleaseTheCounterCannotCoverIsRefusedAndFences() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine engine = engineWith(on);
        LimitRuleEngine.Count count = engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        String counterKey = costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1));
        raw.opsForValue().set(counterKey, "100");   // spend the counter should carry is missing

        count.release();

        assertThat(plainValue(counterKey)).as("never clamped to zero").isEqualTo(100);
        assertThat(trust.read(orgTag()).trusted()).as("the tag is fenced until recovery").isFalse();
    }

    /**
     * v1 qualification Q02.16 (25 September 2026), the case map's X9: a supra-tenant cost rule that only WARNS was reserved
     * and manifested with the tenant's counters - two tags, two reserve calls, one manifest carrying one tag and one
     * generation, and one marker key that the second call overwrote. Its release named both tags' counters against one
     * marker. While the manifest is on, a request that would reserve on a supra-tenant cost counter - enforcing or not -
     * is refused before anything is reserved, explicitly and counted, like the enforcing ceiling always was.
     */
    @Test
    void aWarnOnlySupraTenantCostRuleIsRefusedWhileTheManifestIsOnAndNothingIsReserved() {
        UUID rootScope = Derivation.rootScopeId();
        LimitRule rootWarn = new LimitRule(UUID.nameUUIDFromBytes(("root-warn-cost-" + orgId).getBytes()), rootScope,
                Map.of(), List.of(), LimitAmount.COST, new BigDecimal("1000"), calendarWindow(LimitWindow.Unit.MONTH, 1),
                LimitAction.WARN, LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(rootScope)).thenReturn(List.of(rootWarn));
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));

        assertThat(count.costVerdict()).as("refused before any reservation, never served unmanifested")
                .isEqualTo(RuleCostVerdict.UNRECORDED);
        assertThat(on.calls).as("no manifest rows for a request the manifest cannot account for").isEmpty();
        assertThat(raw.keys("*" + rootWarn.id() + "*")).as("the supra-tenant counter was not reserved").isEmpty();
        assertThat(plainValue(costRuleKey(calendarWindow(LimitWindow.Unit.MONTH, 1))))
                .as("the tenant counter was never created").isEqualTo(-1);
        count.release();
        assertThat(on.calls).as("and its release manufactures nothing").isEmpty();
        assertThat(meters.counter(LimitRuleEngine.ERRORS, "stage", "manifest_unsupported").count()).isEqualTo(1.0);
    }

    @Test
    void theRecordedGenerationIsTheOneTheReserveWasMadeIn() {
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(count.wouldRefuse()).isNull();
        long recorded = trust.trusted(count.manifestTag).map(BudgetTrustStore.Trust::generation).orElseThrow();
        assertThat(on.calls.get(1)).isEqualTo("transition:ADMITTED:g" + recorded);
        // The transient-fence retry re-reserves under the resolved trust; recordReserveOutcome reads the generation
        // from the TrackedCost the successful run set, so a retry into a newer generation is what gets recorded. That
        // path needs a stale cached trust to drive and is not exercised here (the in-memory store never goes stale).
    }

    // ── Slice S4a: enforcing configurations the manifest does not cover are refused while it is on ──────────────

    private LimitRule modelCostRule(String model, String budget) {
        return new LimitRule(UUID.nameUUIDFromBytes(("model-cost-" + model + orgId).getBytes()),
                orgScope, Map.of(LimitAttribute.MODEL, model), List.of(),
                LimitAmount.COST, new BigDecimal(budget), calendarWindow(LimitWindow.Unit.MONTH, 1),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    @Test
    void anEnforcingPerAttemptModelCostRuleIsRefusedUnrecordedWhileTheManifestIsOnAndReservesNothing() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(modelCostRule("m-expensive", "2")));
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine engine = engineWith(on);
        LimitRuleEngine.Count count = engine.attemptForModel(budgetBundle(), orgPath, "m-expensive", 0, new BigDecimal("0.5"), null);
        assertThat(count.costVerdict()).isEqualTo(RuleCostVerdict.UNRECORDED);
        assertThat(count.unrecorded()).isEqualTo("model_cost_rule_unsupported");
        assertThat(on.calls).as("nothing prepared, nothing reserved").isEmpty();
        assertThat(meters.get("pointsman.limits.engine.errors").tag("stage", "manifest_unsupported").counter().count()).isEqualTo(1);
        // With the manifest off the same rule reserves as it always did.
        RecordingManifest off = new RecordingManifest(false);
        assertThat(engineWith(off).attemptForModel(budgetBundle(), orgPath, "m-expensive", 0, new BigDecimal("0.5"), null).costVerdict())
                .isEqualTo(RuleCostVerdict.ADMIT);
    }

    @Test
    void anEnforcingPlatformCostCeilingIsRefusedUnrecordedWhileTheManifestIsOnAndReservesNothing() {
        props.setGlobalBudgetMicros(5_000_000L);   // a platform-wide cost ceiling: a supra-tenant cost counter
        monthlyBudgetOfOne();
        RecordingManifest on = new RecordingManifest(true);
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.5"));
        assertThat(count.costVerdict()).isEqualTo(RuleCostVerdict.UNRECORDED);
        assertThat(count.unrecorded()).isEqualTo("platform_cost_ceiling_unsupported");
        assertThat(on.calls).as("refused before PREPARE: nothing to release later").isEmpty();
        count.release();
        assertThat(on.calls).isEmpty();
    }

    /** Slice S4a's expiry rule, on the path that CREATES counters: the reserve installs the absolute horizon - the
     *  period's end plus the grace - as a duration from its own clock, per touch; the apply re-asserts the same horizon
     *  (ReconcileApplierTest); epoch activation adopts counters into the set without touching their expiry. */
    @Test
    void theReserveInstallsTheCountersAbsoluteExpiryHorizon() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        LimitRuleEngine engine = engine(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        assertThat(engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.1")).wouldRefuse()).isNull();
        long periodEnd = dev.pointsman.gateway.core.limit.CalendarBucket.of(monthly, MID_MONTH).end().toEpochMilli();
        long expectedTtl = periodEnd - MID_MONTH.toEpochMilli() + LimitRuleEngine.BUCKET_GRACE_MILLIS;
        Long ttl = raw.getExpire(costRuleKey(monthly), java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(ttl).isNotNull();
        assertThat(Math.abs(ttl - expectedTtl)).as("period remaining plus the grace, from the engine's clock").isLessThan(5_000);
        // A second touch re-asserts it rather than extending it.
        assertThat(engine.attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.1")).wouldRefuse()).isNull();
        Long again = raw.getExpire(costRuleKey(monthly), java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(Math.abs(again - expectedTtl)).isLessThan(5_000);
    }

    /** Slice S4b: with transaction-first on, reconcile runs NO cost adjustment; the block says DEFERRED and the counter
     *  holds the estimate until the applier runs the OWED operation the settlement transaction writes. */
    @Test
    void withTransactionFirstTheReconcileDefersTheCostAdjustmentToTheApplier() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        RecordingManifest on = new RecordingManifest(true) {
            @Override public boolean transactionFirst() { return true; }
        };
        LimitRuleEngine.Count count = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(count.wouldRefuse()).isNull();
        count.reconcile(0, new BigDecimal("0.000035"));
        assertThat(raw.opsForValue().get(costRuleKey(monthly))).as("the estimate stays on the counter").isEqualTo("900000");
        dev.pointsman.gateway.tenancy.SettlementReservation s = count.settlementReservation();
        assertThat(s.counters.get(0).legacyAdjustment).isEqualTo("DEFERRED");
        assertThat(s.counters.get(0).reservedMicros).isEqualTo(900_000);
        // A release is still immediate: nothing was spent, and the rows say RELEASED.
        LimitRuleEngine.Count released = engineWith(on).attempt(budgetBundle(), orgPath, 0, new BigDecimal("0.05"));
        released.release();
        assertThat(raw.opsForValue().get(costRuleKey(monthly))).isEqualTo("900000");
        assertThat(released.settlementReservation()).isNull();
    }
}
