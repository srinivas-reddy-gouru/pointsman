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

        shadow = new LimitCountingShadow(snapshot, props, registryProvider, executorProvider, meters,
                java.time.Clock.systemUTC(), new PlatformCeilingRules(props), noDefaultKey());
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

    private static DefaultKeyCeilingRules noDefaultKey() {
        return new DefaultKeyCeilingRules(new io.illg.gateway.tenancy.AuthProperties(null, null),
                new RateLimitProperties());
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
            LimitCountingShadow.Count count = shadow.attempt(bundle, orgPath, 500, null);
            rpm.acquire(bundle);
            TpmReservation res = tpm.reserve(bundle, 500);
            res.reconcile(700);                      // the truth is LARGER than the estimate
            count.reconcileAndCompare(700, null);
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
                LimitCountingShadow.Count count = shadow.attempt(bundle, orgPath, 0, null);
                rpm.acquire(bundle);
                count.reconcileAndCompare(0, null);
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

    // ── cost: calendar buckets beside the tumbling column budget ──────────────────────────

    /** Mid-month, mid-week, midday UTC: no calendar boundary coincides with the engine's
     *  epoch-aligned day except the daily-UTC-midnight case, which coincides BY DESIGN. */
    private static final java.time.Instant MID_MONTH = java.time.Instant.parse("2026-08-15T12:00:00Z");

    private LimitCountingShadow costShadow;
    private BudgetDimension columnBudget;

    @SuppressWarnings("unchecked")
    private void costSetUp() {
        java.time.Clock fixed = java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC);
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor), new FixedWindowStrategy(executor, fixed)),
                "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<io.illg.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);
        costShadow = new LimitCountingShadow(snapshot, props, registryProvider, executorProvider,
                meters, fixed, new PlatformCeilingRules(props), noDefaultKey());
        columnBudget = new BudgetDimension(new RateLimiter(), reg, props, mock(BudgetOracle.class));
    }

    private static LimitWindow calendarWindow(LimitWindow.Unit unit, Integer day) {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, unit,
                new io.illg.gateway.core.limit.CalendarAnchor(
                        java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, day));
    }

    private LimitRule orgCostRule(String budget, LimitWindow window) {
        return new LimitRule(Derivation.limitRuleId("org", "budget", orgId), orgScope,
                Map.of(), List.of(), LimitAmount.COST, new BigDecimal(budget), window,
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private IdentityBundle budgetBundle(String orgBudget) {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE,
                new Limits(null, null, new BigDecimal(orgBudget), null), List.of());
    }

    private String costRuleKey(LimitWindow window) {
        return LimitCountingShadow.KEY_PREFIX + Derivation.limitRuleId("org", "budget", orgId)
                + ":" + io.illg.gateway.core.limit.CalendarBucket.of(window, MID_MONTH).id();
    }

    private long plainValue(String key) {
        String v = raw.opsForValue().get(key);
        return v == null ? -1 : Long.parseLong(v);
    }

    private double detail(String kind) {
        var c = meters.find(LimitCountingShadow.DETAIL)
                .tag("metric", "budget").tag("kind", kind).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("cost: reserved and reconciled lands on the rule counter as it lands on the column counter - and the bucket expires after its period")
    void costLandsOnBothCountersAlike() {
        LimitWindow daily = calendarWindow(LimitWindow.Unit.DAY, null);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("100", daily)));
        costSetUp();
        IdentityBundle bundle = budgetBundle("100");

        for (int i = 0; i < 3; i++) {
            // the rule side and the column side, same lifecycle: estimate reserved, truth reconciled
            LimitCountingShadow.Count count = costShadow.attempt(bundle, orgPath, 0, new BigDecimal("0.05"));
            BudgetReservation res = columnBudget.reserve(bundle, "gpt-4o", "chat", new BigDecimal("0.05"));
            res.reconcile(new BigDecimal("0.07"));               // the truth is LARGER than the estimate
            count.reconcileAndCompare(0, new BigDecimal("0.07"));
        }

        long ruleMicros = plainValue(costRuleKey(daily));
        long columnMicros = plainValue(FixedWindowStrategy.windowKey(
                new CounterKey("budget:org=" + orgId, CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED),
                MID_MONTH.toEpochMilli() / props.getBudgetWindowMillis()));
        assertThat(ruleMicros)
                .as("3 x 70000 micros after reconciliation, both sides")
                .isEqualTo(210_000).isEqualTo(columnMicros);

        // daily-at-UTC-midnight is the one calendar window whose period IS the engine's epoch-aligned
        // day, so the totals agree and the periods agree: every comparison lands on agree
        assertThat(outcome("agree")).isEqualTo(3);
        assertThat(outcome("diverge")).isZero();

        // the bucket outlives its period - and no longer than period-remaining plus the grace
        Long ttl = raw.getExpire(costRuleKey(daily), java.util.concurrent.TimeUnit.MILLISECONDS);
        long remaining = io.illg.gateway.core.limit.CalendarBucket.of(daily, MID_MONTH)
                .end().toEpochMilli() - MID_MONTH.toEpochMilli();
        assertThat(ttl)
                .as("expiry outlives the period by the grace, so late reconciliation still lands")
                .isGreaterThan(remaining)
                .isLessThanOrEqualTo(remaining + LimitCountingShadow.BUCKET_GRACE_MILLIS);
    }

    @Test
    @DisplayName("cost: a monthly calendar bucket remembers what the engine's tumbling day forgot - divergence classified kind=window, not amount")
    void monthlyBucketDivergenceIsClassifiedAsWindow() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("100", monthly)));
        costSetUp();
        IdentityBundle bundle = budgetBundle("100");

        // spend from EARLIER IN THE MONTH: inside the rule's calendar period, outside the engine's
        // tumbling day - the exact thing the flip will change about when a budget resets
        raw.opsForValue().set(costRuleKey(monthly), "999000");

        LimitCountingShadow.Count count = costShadow.attempt(bundle, orgPath, 0, new BigDecimal("0.05"));
        BudgetReservation res = columnBudget.reserve(bundle, "gpt-4o", "chat", new BigDecimal("0.05"));
        res.reconcile(new BigDecimal("0.05"));
        count.reconcileAndCompare(0, new BigDecimal("0.05"));

        assertThat(plainValue(costRuleKey(monthly))).isEqualTo(999_000 + 50_000);
        assertThat(outcome("diverge")).isEqualTo(1);
        assertThat(detail("window"))
                .as("mid-month, the monthly period began Aug 1 while the engine's day began Aug 15 "
                        + "- the named calendar-vs-tumbling divergence")
                .isEqualTo(1);
        assertThat(detail("amount")).as("not a counting bug").isZero();
    }

    @Test
    @DisplayName("NOTHING REFUSES: a cost rule driven past its budget throws nothing - the reservation reports it and the request proceeds")
    void overBudgetCostRuleRefusesNothing() {
        LimitWindow daily = calendarWindow(LimitWindow.Unit.DAY, null);
        // the rule's budget is 1 unit = 1,000,000 micros; each request spends 0.4 units
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", daily)));
        costSetUp();
        IdentityBundle bundle = budgetBundle("100");

        var refused = new java.util.ArrayList<String>();
        assertThatCode(() -> {
            for (int i = 0; i < 3; i++) {
                LimitCountingShadow.Count count =
                        costShadow.attempt(bundle, orgPath, 0, new BigDecimal("0.4"));
                refused.add(count.wouldRefuse());
                BudgetReservation res = columnBudget.reserve(bundle, "gpt-4o", "chat", new BigDecimal("0.4"));
                res.reconcile(new BigDecimal("0.4"));
                count.reconcileAndCompare(0, new BigDecimal("0.4"));
            }
        }).as("the third request breaches the budget: reported, never refused, never thrown")
                .doesNotThrowAnyException();

        assertThat(refused)
                .as("two fit; the third is TOLD which counter ran out - and nothing more happens")
                .containsExactly(null, null, "budget:org");
        assertThat(plainValue(costRuleKey(daily)))
                .as("all-or-nothing: the breaching request reserved nothing, the counter holds two")
                .isEqualTo(800_000L);
        assertThat(outcome("error")).isZero();
        var wr = meters.find(LimitCountingShadow.WOULD_REFUSE)
                .tag("metric", "budget").tag("level", "org").counter();
        assertThat(wr).isNotNull();
        assertThat(wr.count()).isEqualTo(1);
    }

    // ── all counters, one operation ───────────────────────────────────────────────────────

    private LimitRule ruleAt(UUID org, String kind, LimitAmount amount, String budget) {
        return new LimitRule(Derivation.limitRuleId("org", kind, org), Derivation.orgScopeId(org),
                Map.of(), List.of(), amount, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private long usedOrAbsent(String bucketKeyScope, long capacity) {
        String stored = (String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(bucketKeyScope,
                        CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED)), "tokens");
        return stored == null ? -1 : capacity - (long) Double.parseDouble(stored);
    }

    @Test
    @DisplayName("ALL OR NONE: a counter with no room leaves the others untouched, proven by reading them after")
    void counterWithNoRoomLeavesOthersUntouched() {
        // three counters; the token counter can never fit the estimate
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100"),
                orgRule("tpm", LimitAmount.TOKENS, "300"),
                orgCostRule("100", calendarWindow(LimitWindow.Unit.DAY, null))));
        costSetUp();
        IdentityBundle bundle = TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE,
                new Limits(100, 10_000, new BigDecimal("100"), null), List.of());

        LimitCountingShadow.Count count =
                costShadow.attempt(bundle, orgPath, 400, new BigDecimal("0.05"));

        assertThat(count.wouldRefuse())
                .as("the operation says WHICH counter ran out")
                .isEqualTo("tpm:org");
        assertThat(usedOrAbsent(LimitCountingShadow.KEY_PREFIX
                + Derivation.limitRuleId("org", "rpm", orgId), 100))
                .as("the request counter was never touched - not even created")
                .isEqualTo(-1);
        assertThat(raw.opsForValue().get(costRuleKey(calendarWindow(LimitWindow.Unit.DAY, null))))
                .as("the cost counter was never touched - not even created")
                .isNull();

        count.reconcileAndCompare(0, new BigDecimal("0.05"));
        assertThat(usedOrAbsent(LimitCountingShadow.KEY_PREFIX
                + Derivation.limitRuleId("org", "rpm", orgId), 100))
                .as("nothing was reserved, so nothing reconciles either")
                .isEqualTo(-1);
    }

    @Test
    @DisplayName("THE CONCURRENCY PIN: two requests arrive together where only one fits - exactly one reserves, the other is told which counter ran out")
    void twoConcurrentRequestsWhereOnlyOneFits() throws InterruptedException {
        // 200 repetitions: each round is a fresh org whose token counter fits ONE 400-token
        // estimate (capacity 500), raced by two virtual threads through a barrier. A non-atomic
        // per-counter implementation lets the loser burn the request counter before discovering
        // the token counter is spent - caught by the request-counter read below.
        final int rounds = 200;
        for (int round = 0; round < rounds; round++) {
            UUID org = UUID.randomUUID();
            UUID orgScopeId = Derivation.orgScopeId(org);
            ScopePath path = ScopePathShadow.derive(null, org).path();
            when(snapshot.rulesAt(orgScopeId)).thenReturn(List.of(
                    ruleAt(org, "rpm", LimitAmount.REQUESTS, "100"),
                    ruleAt(org, "tpm", LimitAmount.TOKENS, "500")));
            IdentityBundle bundle = TestBundles.bundle(keyId, true, org, null, null,
                    Limits.NONE, Limits.NONE, Limits.NONE, new Limits(100, 10_000, null, null), List.of());

            var barrier = new java.util.concurrent.CyclicBarrier(2);
            String[] refused = new String[2];
            int reservedCount = countAdmitted(2, idx -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                LimitCountingShadow.Count c = shadow.attempt(bundle, path, 400, null);
                refused[idx] = c.wouldRefuse();
                return c.wouldRefuse() == null;
            });

            assertThat(reservedCount).as("round %d: exactly one reserves", round).isEqualTo(1);
            assertThat(used(LimitCountingShadow.KEY_PREFIX
                    + Derivation.limitRuleId("org", "tpm", org), 500))
                    .as("round %d: the token counter holds ONE reservation", round).isEqualTo(400);
            assertThat(used(LimitCountingShadow.KEY_PREFIX
                    + Derivation.limitRuleId("org", "rpm", org), 100))
                    .as("round %d: the loser burned NO request - all or nothing under the race", round)
                    .isEqualTo(1);
            assertThat(refused[0] == null ? refused[1] : refused[0])
                    .as("round %d: the loser is told which counter ran out", round)
                    .isEqualTo("tpm:org");
        }
    }

    // ── the flip: the rule counters decide ────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private LimitCountingShadow decideShadow(java.time.Clock clock) {
        return decideShadow(clock, noDefaultKey());
    }

    @SuppressWarnings("unchecked")
    private LimitCountingShadow decideShadow(java.time.Clock clock, DefaultKeyCeilingRules defaultKey) {
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor), new FixedWindowStrategy(executor, clock)),
                "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<io.illg.gateway.redis.RedisScriptExecutor> executorProvider = mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);
        return new LimitCountingShadow(snapshot, props, registryProvider, executorProvider,
                meters, clock, new PlatformCeilingRules(props), defaultKey);
    }

    /** The shared anonymous consumer: the ONE bundle with no credential, limits from config. */
    private static IdentityBundle anonBundle(Integer rpm, Integer tpm, String budgetUsd) {
        return TestBundles.bundle(null, true, null, null, null,
                new Limits(rpm, tpm, budgetUsd == null ? null : new BigDecimal(budgetUsd), null),
                Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private static DefaultKeyCeilingRules defaultKeyConfig(Integer rpm, Integer tpm, String budgetUsd) {
        return new DefaultKeyCeilingRules(new io.illg.gateway.tenancy.AuthProperties(null,
                new io.illg.gateway.tenancy.AuthProperties.DefaultKey(
                        budgetUsd == null ? null : new BigDecimal(budgetUsd), rpm, tpm, null)),
                new RateLimitProperties());
    }

    @Test
    @DisplayName("A DEFAULT-KEY REQUEST IS RULE-DECIDED: the anonymous consumer's config caps refuse from the rule side, and never touch an authenticated key")
    void defaultKeyRequestIsRuleDecided() {
        ScopePath anonPath = ScopePathShadow.derive(null, null).path();
        LimitCountingShadow decider = decideShadow(java.time.Clock.systemUTC(),
                defaultKeyConfig(2, null, null));
        IdentityBundle anon = anonBundle(2, null, null);

        assertThat(decider.attempt(anon, anonPath, 0, null).wouldRefuse()).isNull();
        assertThat(decider.attempt(anon, anonPath, 0, null).wouldRefuse()).isNull();
        LimitCountingShadow.Count third = decider.attempt(anon, anonPath, 0, null);
        assertThat(third.wouldRefuse())
                .as("the third keyless request exceeds the configured rpm of two - refused by "
                        + "the RULE, at the key level the anonymous consumer lives at")
                .isEqualTo("rpm:key");
        assertThat(third.coversRate("rpm", "key"))
                .as("the rules COVER the slot now: the column fallback no longer stands here")
                .isTrue();

        // an authenticated key NEVER meets the default-key rules
        LimitCountingShadow.Count authed = decider.attempt(bundle(100, 10_000), orgPath, 0, null);
        assertThat(authed.wouldRefuse()).isNull();
        assertThat(authed.coversRate("rpm", "key"))
                .as("no rule resolved for the authenticated key's slot")
                .isFalse();
    }

    @Test
    @DisplayName("BUDGET REMAINING REFLECTS THE CALENDAR PERIOD: spend from earlier in the period counts, where the tumbling day would have forgotten it")
    void budgetRemainingReflectsTheCalendarPeriod() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        IdentityBundle bundle = budgetBundle("100");

        // spend from EARLIER IN THE MONTH - inside the calendar period, outside any tumbling day
        raw.opsForValue().set(costRuleKey(monthly), "900000");

        LimitCountingShadow decider = decideShadow(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        LimitCountingShadow.Count count = decider.attempt(bundle, orgPath, 0, new BigDecimal("0.05"));

        assertThat(count.budgetRemaining())
                .as("the TRUTHFUL number: 1.00 budget - 0.90 spent this month - 0.05 reserved = "
                        + "0.05 left of the MONTH; the tumbling day would have said 0.95")
                .contains(new BigDecimal("0.050000"));
    }

    @Test
    @DisplayName("the default-key BUDGET is rule-decided at the configured number - the enforcement pin the wrong-window mutation must redden")
    void defaultKeyBudgetIsRuleDecided() {
        ScopePath anonPath = ScopePathShadow.derive(null, null).path();
        LimitCountingShadow decider = decideShadow(
                java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC),
                defaultKeyConfig(null, null, "1.00"));
        IdentityBundle anon = anonBundle(null, null, "100");   // the COLUMN cap is far looser

        LimitCountingShadow.Count first = decider.attempt(anon, anonPath, 0, new BigDecimal("0.4"));
        assertThat(first.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        first.reconcileAndCompare(0, new BigDecimal("0.4"));
        decider.attempt(anon, anonPath, 0, new BigDecimal("0.4"))
                .reconcileAndCompare(0, new BigDecimal("0.4"));

        LimitCountingShadow.Count third = decider.attempt(anon, anonPath, 0, new BigDecimal("0.4"));
        assertThat(third.wouldRefuse())
                .as("0.8 held + 0.4 exceeds the configured 1.00 - refused by the rule while the "
                        + "column's 100 would have admitted")
                .isEqualTo("budget:key");
        assertThat(third.costVerdict())
                .as("the gate hears REFUSE, not UNSPOKEN - the rules speak for the default key now")
                .isEqualTo(RuleCostVerdict.REFUSE);
    }

    @Test
    @DisplayName("A CONFIGURED PLATFORM CEILING REFUSES WHEN EXCEEDED - enforced at level global, not tracked")
    void platformCeilingRefusesWhenExceeded() {
        props.setGlobalRpm(2L);   // BEFORE synthesis: the ceiling exists when the property does
        LimitCountingShadow decider = decideShadow(java.time.Clock.systemUTC());
        IdentityBundle bundle = bundle(100, 10_000);

        assertThat(decider.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(decider.attempt(bundle, orgPath, 0, null).wouldRefuse()).isNull();
        LimitCountingShadow.Count third = decider.attempt(bundle, orgPath, 0, null);
        assertThat(third.wouldRefuse())
                .as("the third request exceeds the gateway-wide ceiling of two - and the "
                        + "verdict names the platform level")
                .isEqualTo("rpm:global");
        assertThat(third.coversRate("rpm", "global"))
                .as("the rules COVER the global slot now - the column verdict no longer stands there")
                .isTrue();
    }

    @Test
    @DisplayName("THE MEASURED CHANGE DECIDES: a monthly budget accumulates across its period - a day later the spend is still there")
    void monthlyBudgetAccumulatesAcrossItsPeriod() {
        LimitWindow monthly = calendarWindow(LimitWindow.Unit.MONTH, 1);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgCostRule("1", monthly)));
        IdentityBundle bundle = budgetBundle("100");

        // day one: spend 0.9 of the 1.0 monthly budget
        LimitCountingShadow dayOne = decideShadow(java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC));
        LimitCountingShadow.Count first = dayOne.attempt(bundle, orgPath, 0, new BigDecimal("0.9"));
        assertThat(first.wouldRefuse()).isNull();
        first.reconcileAndCompare(0, new BigDecimal("0.9"));

        // a day later: the engine's tumbling window has RESET - the monthly period has not
        LimitCountingShadow dayTwo = decideShadow(java.time.Clock.fixed(
                MID_MONTH.plus(java.time.Duration.ofDays(1)), java.time.ZoneOffset.UTC));
        LimitCountingShadow.Count second = dayTwo.attempt(bundle, orgPath, 0, new BigDecimal("0.2"));
        assertThat(second.wouldRefuse())
                .as("yesterday's 0.9 still counts against the month: 0.9 + 0.2 > 1.0 - the "
                        + "budget lasts its configured period instead of silently refreshing daily")
                .isEqualTo("budget:org");
        assertThat(second.costVerdict()).isEqualTo(RuleCostVerdict.REFUSE);

        // and where no cost rule resolves at all, the verdict is UNSPOKEN, never REFUSE
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of());
        LimitCountingShadow.Count none = dayTwo.attempt(bundle, orgPath, 0, new BigDecimal("0.2"));
        assertThat(none.costVerdict())
                .as("config-derived limits project no rows - absence is non-comparability, "
                        + "and the column gate keeps deciding there")
                .isEqualTo(RuleCostVerdict.UNSPOKEN);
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
            LimitCountingShadow.Count count = shadow.attempt(bundle, orgPath, 500, null);
            count.reconcileAndCompare(700, null);
        }
        long perOpMicros = (System.nanoTime() - start) / iterations / 1_000;
        System.out.println("[limit-counts cost] full rule-side cycle (atomic attempt-reserve + "
                + "reconcile + compare, 2 counters): ~" + perOpMicros + " us per request");
        assertThat(perOpMicros).as("sanity ceiling only - not a benchmark").isLessThan(50_000);
    }
}
