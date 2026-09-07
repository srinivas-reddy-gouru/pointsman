package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.RequestEndpoint;
import dev.pointsman.gateway.core.limit.LimitAction;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.LimitWindow;
import dev.pointsman.gateway.core.limit.PlatformCeiling;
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
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * THE SECOND CALL. A supra-tenant ceiling cannot share a slot with the tenant counters a request
 * also touches, so it reserves separately - and everything that made ONE call correct has to
 * survive being two.
 *
 * <p>The load-bearing test here is {@link #aTenantRefusalGivesTheCeilingItsReservationBack}. The
 * others would pass against a naive split; that one fails against it, and the way it fails is a
 * global ceiling silently counting traffic that never proceeded.
 */
class PlatformSlotReserveTest extends AbstractRedisStrategyTest {

    private static final java.time.Instant MID_MONTH = java.time.Instant.parse("2026-08-15T12:00:00Z");
    private static final java.time.Clock CLOCK =
            java.time.Clock.fixed(MID_MONTH, java.time.ZoneOffset.UTC);

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();
    private final UUID keyId = UUID.randomUUID();

    private RateLimitProperties props;
    private LimitRuleSnapshot snapshot;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // frozen: no refill during the test
        props.setTpmWindowMillis(86_400_000);
        snapshot = mock(LimitRuleSnapshot.class);
        meters = new SimpleMeterRegistry();
        // The ceiling's key is FIXED by construction - one counter for the whole deployment, the
        // same id in every test method - so unlike the per-random-org keys elsewhere in this
        // package it accumulates across methods on the shared container. Flushing is the point of
        // the fixed identity, not a workaround for it.
        raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
            c.serverCommands().flushDb();
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private LimitRuleEngine engine() {
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, CLOCK)), "token-bucket");
        ObjectProvider<RateLimitStrategyRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(reg);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider =
                mock(ObjectProvider.class);
        when(executorProvider.getIfAvailable()).thenReturn(executor);
        return new LimitRuleEngine(snapshot, props, registryProvider, executorProvider,
                meters, CLOCK, new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(
                        new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                        new RateLimitProperties()));
    }

    private IdentityBundle bundle() {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, new Limits(null), List.of());
    }

    private LimitRule orgRule(String kind, LimitAmount amount, String budget) {
        return new LimitRule(Derivation.limitRuleId("org", kind, orgId), orgScope,
                Map.of(), List.of(), amount, new BigDecimal(budget),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null);
    }

    /** The ceiling's own key, built the way production builds it: fixed tag, synthesized rule id. */
    private static String ceilingKey(String metric) {
        return CounterSlot.tagged(CounterSlot.PLATFORM_TAG, LimitRuleEngine.KEY_PREFIX
                + UUID.nameUUIDFromBytes(("illg:platform:" + metric).getBytes(StandardCharsets.UTF_8)));
    }

    private String orgKey(String kind) {
        return CounterSlot.tagged(orgScope.toString(),
                LimitRuleEngine.KEY_PREFIX + Derivation.limitRuleId("org", kind, orgId));
    }

    /** Tokens consumed on a counter, or -1 when the counter was never created. */
    private long used(String scope, long capacity) {
        String stored = (String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(scope,
                        CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED)), "tokens");
        return stored == null ? -1 : capacity - (long) Double.parseDouble(stored);
    }

    @Test
    @DisplayName("M-CEILING-ON-ITS-OWN-SLOT: both counters enforce, and their keys hash-tag apart")
    void theCeilingAndTheTenantCounterBothMoveOnDifferentSlots() {
        props.setGlobalRpm(100L);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgRule("rpm", LimitAmount.REQUESTS, "100")));

        assertThat(engine().attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null).wouldRefuse()).isNull();

        assertThat(used(ceilingKey("rpm"), 100)).as("the ceiling counted").isEqualTo(1);
        assertThat(used(orgKey("rpm"), 100)).as("the tenant counter counted").isEqualTo(1);

        // The whole reason there are two calls: these cannot go in one EVAL under Cluster.
        assertThat(ceilingKey("rpm")).startsWith("{" + CounterSlot.PLATFORM_TAG + "}");
        assertThat(orgKey("rpm")).startsWith("{" + orgScope + "}");
    }

    @Test
    @DisplayName("A ceiling refusal moves no tenant counter - as it never did, and still must not")
    void theCeilingRefusesBeforeAnyTenantCounterMoves() {
        props.setGlobalRpm(1L);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgRule("rpm", LimitAmount.REQUESTS, "100")));
        LimitRuleEngine engine = engine();

        assertThat(engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null).wouldRefuse())
                .as("the ceiling is spent").isEqualTo("rpm:global");

        assertThat(used(orgKey("rpm"), 100))
                .as("the refused request burned NOTHING at the tenant - the property the single "
                        + "all-or-nothing script gave for free, which the split must not lose")
                .isEqualTo(1);
    }

    /**
     * Review finding 8.9. releaseReserved gave the ceiling its TOKEN reservation back but left the
     * acquisition on the Tracked entry, so the caller's later reconcile(0, ZERO) refunded the same
     * estimate a second time - room the ceiling never held. Latent until slice 1's 8.3 made every
     * refused request reconcile on its way out; live since. The first request stays in flight so
     * the ceiling holds its 300, and the refused request's 100 must come back exactly once.
     */
    @Test
    @DisplayName("8.9: a released ceiling reservation is not refunded a second time by the caller's reconcile")
    void aReleasedReservationIsNotRefundedTwice() {
        props.setGlobalTpm(10_000L);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgRule("rpm", LimitAmount.REQUESTS, "1")));
        LimitRuleEngine engine = engine();

        LimitRuleEngine.Count inFlight = engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 300, null);
        assertThat(inFlight.wouldRefuse()).isNull();
        LimitRuleEngine.Count refused = engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 100, null);
        assertThat(refused.wouldRefuse()).as("the tenant's own limit is spent").isEqualTo("rpm:org");
        assertThat(used(ceilingKey("tpm"), 10_000)).as("the refused 100 was given back once").isEqualTo(300);

        refused.reconcile(0, java.math.BigDecimal.ZERO);   // the throw exit (8.3) reconciles every refusal

        assertThat(used(ceilingKey("tpm"), 10_000))
                .as("a second refund would read 200: tokens the ceiling never reserved")
                .isEqualTo(300);
    }

    @Test
    @DisplayName("M-CEILING-NOT-BURNED-BY-A-TENANT-REFUSAL: the reservation is given back")
    void aTenantRefusalGivesTheCeilingItsReservationBack() {
        props.setGlobalRpm(100L);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgRule("rpm", LimitAmount.REQUESTS, "1")));
        LimitRuleEngine engine = engine();

        assertThat(engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null).wouldRefuse())
                .as("the tenant's own limit is spent").isEqualTo("rpm:org");

        // WITHOUT the release this reads 2: the ceiling reserved on the first call, the tenant
        // call then refused, and the ceiling kept a request that never happened. Tenant refusals
        // are the COMMON refusal, so a rate-limited tenant would burn the deployment's global
        // ceiling with traffic it was never allowed to send.
        assertThat(used(ceilingKey("rpm"), 100))
                .as("the ceiling counts admitted requests only").isEqualTo(1);
    }

    @Test
    @DisplayName("Reconciliation still reaches the ceiling - the second call is not fire-and-forget")
    void theCeilingReconcilesToTheTruthLikeAnyOtherCounter() {
        props.setGlobalTpm(10_000L);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgRule("tpm", LimitAmount.TOKENS, "10000")));
        LimitRuleEngine engine = engine();

        LimitRuleEngine.Count count = engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 500, null);
        assertThat(count.wouldRefuse()).isNull();
        assertThat(used(ceilingKey("tpm"), 10_000)).as("the estimate is reserved").isEqualTo(500);

        count.reconcile(120, null);

        assertThat(used(ceilingKey("tpm"), 10_000))
                .as("the ceiling settles to the truth, not the estimate").isEqualTo(120);
        assertThat(used(orgKey("tpm"), 10_000))
                .as("and so does the tenant counter, through the same call").isEqualTo(120);
    }

    @Test
    @DisplayName("The tightest remaining is folded across BOTH calls, not read off one")
    void theHeaderNumberIsTheTightestOfEitherSlot() {
        props.setGlobalRpm(3L);                       // the ceiling is the tighter of the two
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(orgRule("rpm", LimitAmount.REQUESTS, "100")));

        LimitRuleEngine.Count count = engine().attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null);

        assertThat(count.wouldRefuse()).isNull();
        assertThat(count.rpmRemaining())
                .as("the script can only report what IT saw; the fold across calls happens in the "
                        + "engine now, and reporting the tenant's 99 here would overstate the room")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("Platform rules land at moment one only - they carry no model attribute")
    void theCeilingDoesNotReappearAtMomentTwo() {
        props.setGlobalRpm(100L);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of());
        LimitRuleEngine engine = engine();

        assertThat(engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(used(ceilingKey("rpm"), 100)).isEqualTo(1);

        // Moment two resolves the model-keyed complement. A ceiling counted again here would
        // charge every request twice - once at admission and once per arm.
        engine.attemptForModel(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, "gpt-4o", 0, null, null);

        assertThat(used(ceilingKey("rpm"), 100))
                .as("still one: the two-moment partition holds across the split").isEqualTo(1);
    }
    @Test
    @DisplayName("M-ROOT-SCOPE-RULE-STAYS-ONE-COUNTER: an operator rule at the root is not per-tenant")
    void aRootScopeRuleIsOneCounterForEveryTenant() {
        UUID rootScope = Derivation.rootScopeId();
        LimitRule rootRule = new LimitRule(
                UUID.nameUUIDFromBytes("root-rule".getBytes(StandardCharsets.UTF_8)), rootScope,
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("100"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null);
        when(snapshot.rulesAt(rootScope)).thenReturn(List.of(rootRule));

        UUID orgB = UUID.randomUUID();
        ScopePath pathB = ScopePathShadow.derive(null, orgB).path();
        IdentityBundle bundleB = TestBundles.bundle(UUID.randomUUID(), true, orgB, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, new Limits(null), List.of());

        LimitRuleEngine engine = engine();
        assertThat(engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 0, null).wouldRefuse()).isNull();
        assertThat(engine.attempt(RequestEndpoint.CHAT_COMPLETIONS, bundleB, pathB, 0, null).wouldRefuse()).isNull();

        // The root is the ONE scope above the tenant wall an operator can attach a rule to, so a
        // rule there is counted by every tenant's traffic. Tagged by the REQUESTING tenant it
        // would split into one counter per tenant and an operator's "100 rpm at the root" would
        // enforce at 100 times the tenant count. CounterSlot tags by the COUNTER's tenancy
        // instead, and the root is supra-tenant, so it stays whole.
        assertThat(used(CounterSlot.tagged(CounterSlot.PLATFORM_TAG,
                LimitRuleEngine.KEY_PREFIX + rootRule.id()), 100))
                .as("two tenants, two requests, ONE counter").isEqualTo(2);

        assertThat(raw.keys("*" + rootRule.id() + "*"))
                .as("and exactly one key exists for it - no per-tenant copies")
                .hasSize(1);
    }

    @Test
    @DisplayName("M-RESERVE-SPANS-AT-MOST-TWO-SLOTS: every key a reserve writes is tagged, onto two slots")
    void everyKeyAReserveWritesIsTaggedAndLandsOnAtMostTwoSlots() {
        props.setGlobalRpm(100L);
        props.setGlobalTpm(100_000L);
        props.setGlobalBudgetMicros(1_000_000L);
        LimitWindow day = new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.DAY,
                new dev.pointsman.gateway.core.limit.CalendarAnchor(
                        java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null));
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100"),
                orgRule("tpm", LimitAmount.TOKENS, "100000"),
                new LimitRule(Derivation.limitRuleId("org", "budget", orgId), orgScope,
                        Map.of(), List.of(), LimitAmount.COST, new BigDecimal("50"), day,
                        LimitAction.BLOCK,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));

        assertThat(engine().attempt(RequestEndpoint.CHAT_COMPLETIONS, bundle(), orgPath, 500, new BigDecimal("0.01"), null, null, null)
                .wouldRefuse()).isNull();

        java.util.Set<String> keys = raw.keys("*");
        assertThat(keys).as("the reserve wrote something to look at").isNotEmpty();

        // THE GUARD. An untagged key hashes by its whole name, so it lands on a slot of its own
        // and this count climbs - which is what a new counter family added without a tag rule
        // would look like, and the only symptom it would otherwise have is a CROSSSLOT in
        // production against a real cluster.
        for (String k : keys) {
            assertThat(k).as("every counter key carries a hash tag: %s", k).contains("{").contains("}");
        }
        java.util.Set<Integer> slots = new java.util.HashSet<>();
        for (String k : keys) {
            slots.add(io.lettuce.core.cluster.SlotHash.getSlot(k));
        }
        assertThat(slots)
                .as("a request's counters live on the tenant's slot and the platform slot, and "
                        + "reserveOnce issues exactly one call per slot - a third slot is a call "
                        + "that cannot be made, found here instead of as a CROSSSLOT in production")
                .hasSizeLessThanOrEqualTo(2);
    }
}
