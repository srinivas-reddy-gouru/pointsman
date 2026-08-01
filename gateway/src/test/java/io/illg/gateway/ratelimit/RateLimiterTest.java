package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Orchestration-logic tests for {@link RateLimiter} using stub strategies (no Redis needed). */
class RateLimiterTest {

    private final RateLimiter limiter = new RateLimiter();

    // ---- first-over-wins + rollback --------------------------------------------------------------

    @Test
    void firstOverWinsReleasesEarlierAcquiredScopesButNotTheRejector() {
        StubStrategy key = StubStrategy.allowing("token-bucket");
        StubStrategy user = StubStrategy.allowing("token-bucket");
        StubStrategy org = StubStrategy.denying("sliding-window");

        LimitResult result = limiter.acquire(
                List.of(rule("key", key), rule("user", user), rule("org", org)), 1);

        assertThat(result.allowed()).isFalse();
        assertThat(result.rejectedScope()).isEqualTo("org");            // first-over-wins reports the rejector
        assertThat(result.rejectedStrategy()).isEqualTo("sliding-window");
        assertThat(key.releases.get()).isEqualTo(1);                    // acquired → released
        assertThat(user.releases.get()).isEqualTo(1);
        assertThat(org.releases.get()).isEqualTo(0);                    // rejector acquired nothing → NOT released
    }

    @Test
    void allScopesAdmittedReturnsAllowedAndReleasesNothing() {
        StubStrategy key = StubStrategy.allowing("token-bucket");
        StubStrategy org = StubStrategy.allowing("token-bucket");

        LimitResult result = limiter.acquire(List.of(rule("key", key), rule("org", org)), 1);

        assertThat(result.allowed()).isTrue();
        assertThat(key.releases.get()).isZero();
        assertThat(org.releases.get()).isZero();
    }

    @Test
    void aFailingReleaseIsSwallowedAndDoesNotFailTheRequest() {
        StubStrategy key = StubStrategy.allowingButThrowingOnRelease("token-bucket");
        StubStrategy org = StubStrategy.denying("sliding-window");

        LimitResult result = limiter.acquire(List.of(rule("key", key), rule("org", org)), 1);

        assertThat(result.allowed()).isFalse();                         // still a clean denial, not an exception
        assertThat(result.rejectedScope()).isEqualTo("org");
        assertThat(key.releases.get()).isEqualTo(1);                    // release attempted (threw, was swallowed)
    }

    // ---- reconcile (estimate-before / correct-after) ---------------------------------------------

    @Test
    void reconcileAdjustsEveryAcquiredScopeToTheActualCost() {
        StubStrategy key = StubStrategy.allowing("token-bucket");
        StubStrategy org = StubStrategy.allowing("token-bucket");
        AcquireOutcome outcome = limiter.acquireReserving(
                List.of(rule("key", key), rule("org", org)), 500);      // estimate 500

        limiter.reconcile(outcome, 700);                                // real cost 700

        assertThat(key.adjustedTo).containsExactly(700L);               // every acquired scope reconciled
        assertThat(org.adjustedTo).containsExactly(700L);
    }

    @Test
    void reconcileOnADeniedOutcomeIsANoOp() {
        StubStrategy key = StubStrategy.allowing("token-bucket");
        StubStrategy org = StubStrategy.denying("sliding-window");
        AcquireOutcome outcome = limiter.acquireReserving(
                List.of(rule("key", key), rule("org", org)), 500);

        limiter.reconcile(outcome, 700);

        assertThat(outcome.allowed()).isFalse();
        assertThat(key.adjustedTo).isEmpty();                          // denied → nothing was held to reconcile
    }

    // ---- scope set from the bundle (skip null parents) -------------------------------------------

    @Test
    void scopesForSkipsNullParents() {
        UUID keyId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(keyId, true, orgId, null, null, rpm(100), Limits.NONE, Limits.NONE, rpm(1000), List.of());

        List<ScopeRule> scopes = limiter.scopesFor(bundle, "rpm",
                RateLimiter.RPM, 5000L, 60_000, StubStrategy.allowing("token-bucket"));

        assertThat(scopes).extracting(ScopeRule::label).containsExactly("key", "org", "global");
        assertThat(scopes.get(0).key().scope()).isEqualTo("rpm:key=" + keyId);   // metric-prefixed counter
        assertThat(scopes.get(1).key().scope()).isEqualTo("rpm:org=" + orgId);
        assertThat(scopes.get(1).limit().count()).isEqualTo(1000);      // org's own rpm cap
    }

    /** A LIMIT MEANS WHAT IT SAYS: every counter a bundle resolves to is the scope's TOTAL -
     *  the qualifier slots carry {@link CounterKey#UNQUALIFIED}, never anything request-varying.
     *  Any per-request partition restored to the key (the retired model/type keying, or any
     *  stand-in for it) breaks this shape and multiplies every configured cap. */
    @Test
    void everyCounterIsTheScopeTotal() {
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true,
                UUID.randomUUID(), null, null, rpm(100), Limits.NONE, Limits.NONE, rpm(1000), List.of());

        List<ScopeRule> scopes = limiter.scopesFor(bundle, "rpm",
                RateLimiter.RPM, 5000L, 60_000, StubStrategy.allowing("token-bucket"));

        assertThat(scopes).isNotEmpty().allSatisfy(s -> assertThat(s.key().descriptor())
                .as("one counter per scope: no implicit partition rides in the qualifier slots")
                .endsWith(":" + CounterKey.UNQUALIFIED + ":" + CounterKey.UNQUALIFIED));
    }

    @Test
    void standaloneKeyResolvesToKeyAndGlobalOnly() {
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true, null, null, null, rpm(50), Limits.NONE, Limits.NONE, Limits.NONE, List.of());

        List<ScopeRule> scopes = limiter.scopesFor(bundle, "rpm",
                RateLimiter.RPM, 5000L, 60_000, StubStrategy.allowing("token-bucket"));

        assertThat(scopes).extracting(ScopeRule::label).containsExactly("key", "global");
    }

    @Test
    void aPresentLevelWithNoLimitForTheMetricIsSkipped() {
        // org is present but has no rpm cap (Limits.NONE) → its scope is omitted; only key + global remain.
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true, UUID.randomUUID(), null, null, rpm(100), Limits.NONE, Limits.NONE, Limits.NONE, List.of());

        List<ScopeRule> scopes = limiter.scopesFor(bundle, "rpm",
                RateLimiter.RPM, 5000L, 60_000, StubStrategy.allowing("token-bucket"));

        assertThat(scopes).extracting(ScopeRule::label).containsExactly("key", "global");
    }

    @Test
    void safeByDefault_childAboveParentIsStillBoundedByTheParentScope() {
        // Slice 2a documentation: the write clamp is honesty, not security. Even if a child were stored
        // ABOVE its parent (rpm key=1000 under app=100), enforcement is independent-per-level — BOTH become
        // their own scope and a request must pass both, so the parent's tighter cap (100) binds. Min-wins is
        // structural: the high child value loosens nothing. (Contrast P5c, where a loosening row DID loosen.)
        UUID keyId = UUID.randomUUID();
        UUID appId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(keyId, true, orgId, appId, null, rpm(1000), Limits.NONE, rpm(100), Limits.NONE, List.of());

        List<ScopeRule> scopes = limiter.scopesFor(bundle, "rpm",
                RateLimiter.RPM, null, 60_000, StubStrategy.allowing("token-bucket"));

        // both the high child and the low parent are enforced independently — the min (app=100) is the floor
        assertThat(scopes).extracting(ScopeRule::label).containsExactly("key", "app");
        assertThat(scopes.get(0).limit().count()).isEqualTo(1000);   // key's own (high) cap
        assertThat(scopes.get(1).limit().count()).isEqualTo(100);    // app's tighter cap — the binding one
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static ScopeRule rule(String label, RateLimitStrategy strategy) {
        return new ScopeRule(label, new CounterKey(label + "=x", "gpt-4", "chat"), strategy, new Limit(10, 60_000));
    }

    private static Limits rpm(int rpm) {
        return new Limits(rpm, null, null, null);
    }

    /** A deterministic strategy: always-allow or always-deny, optionally throwing on release. */
    static final class StubStrategy implements RateLimitStrategy {
        private final String name;
        private final boolean allow;
        private final boolean throwOnRelease;
        final AtomicInteger releases = new AtomicInteger();
        final java.util.List<Long> adjustedTo = new java.util.concurrent.CopyOnWriteArrayList<>();

        private StubStrategy(String name, boolean allow, boolean throwOnRelease) {
            this.name = name;
            this.allow = allow;
            this.throwOnRelease = throwOnRelease;
        }

        static StubStrategy allowing(String name) {
            return new StubStrategy(name, true, false);
        }

        static StubStrategy denying(String name) {
            return new StubStrategy(name, false, false);
        }

        static StubStrategy allowingButThrowingOnRelease(String name) {
            return new StubStrategy(name, true, true);
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Acquisition tryAcquire(CounterKey key, long cost, Limit limit) {
            return allow
                    ? Acquisition.acquired(List.of("stub:" + name + ":" + key.scope()), cost, 0, 100)
                    : Acquisition.DENIED;
        }

        @Override
        public void release(Acquisition acquisition) {
            releases.incrementAndGet();
            if (throwOnRelease) {
                throw new RuntimeException("simulated release failure");
            }
        }

        @Override
        public void adjust(Acquisition acquisition, long actualCost) {
            adjustedTo.add(actualCost);
        }
    }
}
