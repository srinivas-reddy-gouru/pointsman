package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.CalendarAnchor;
import dev.pointsman.gateway.core.limit.CalendarBucket;
import dev.pointsman.gateway.core.limit.LimitAction;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.LimitWindow;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import dev.pointsman.gateway.core.store.CoreProjector;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1 (batch 45): a tenant that existed at backup time, first budgeted AFTER the backup, PostgreSQL restored and the
 * counter Redis lost. Before the repair the restored gateway started the tag at generation 1 TRUSTED with its counters
 * at zero and admitted the post-backup spend again (reproduced: 1.6 USD admitted against a 1.0 USD cap,
 * {@code evidence/batch45/p1-reproduction}). Real engine, trust store, activator and attestation over real PostgreSQL
 * (Flyway) and real Redis; each "replica" is its own engine and trust store, like a restarted gateway.
 *
 * <p>A "restore" here is what a restore does to these two stores: the tag's trust and init rows vanish (the backup
 * predates them) and, for a Redis loss, its counter, epoch and counter set vanish. Spend is never seeded from anywhere.
 */
class BudgetRestoreRecoveryTest extends AbstractRedisStrategyTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static JdbcTemplate jdbc;
    static TransactionTemplate tx;

    @BeforeAll
    static void migrate() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    }

    private final LimitWindow monthly = new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
            new CalendarAnchor(ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, 1));
    private LimitRuleSnapshot snapshot;

    /** One tenant: its own scope, a 1 USD monthly org cap, a bundle. */
    final class Tenant {
        final UUID orgId = UUID.randomUUID();
        final ScopePath path = ScopePathShadow.derive(null, orgId).path();
        final String tag = Derivation.orgScopeId(orgId).toString();
        final IdentityBundle bundle = TestBundles.bundle(UUID.randomUUID(), true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());

        Tenant(Instant createdAt) {
            if (createdAt != null) {
                new CoreProjector(jdbc).projectOrganization(orgId, "org-" + orgId, "ACTIVE", createdAt);
            }
            when(snapshot.rulesAt(Derivation.orgScopeId(orgId))).thenReturn(List.of(new LimitRule(
                    Derivation.limitRuleId("org", "budget", orgId), Derivation.orgScopeId(orgId), Map.of(), List.of(),
                    LimitAmount.COST, new BigDecimal("1"), monthly, LimitAction.BLOCK, LimitAttribute.SCOPE, null)));
        }

        String costKey() {
            return CounterSlot.tagged(tag, LimitRuleEngine.KEY_PREFIX + Derivation.limitRuleId("org", "budget", orgId)
                    + ":" + CalendarBucket.of(monthly, Instant.now()).id());
        }

        /** PostgreSQL restored from a backup older than this tag's first budgeted reservation. */
        void restoreDatabaseFromBeforeFirstSpend() {
            jdbc.update("delete from budget_counter_init where tag = ?", tag);
            jdbc.update("delete from budget_trust where tag = ?", tag);
        }

        void loseRedis() {
            raw.delete(List.of(costKey(), LimitRuleEngine.epochKey(tag), LimitRuleEngine.countersKey(tag)));
        }

        Map<String, Object> row() {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "select generation, state, activation_state, recovery_id from budget_trust where tag = ?", tag);
            return rows.isEmpty() ? null : rows.get(0);
        }
    }

    /** One gateway process: its own engine, trust store and boundary (a restart is a new Replica). */
    record Replica(LimitRuleEngine engine, JdbcBudgetTrustStore store, BudgetRecoveryBoundary boundary) {
        LimitRuleEngine.Count spend(Tenant t, String usd) {
            return engine.attempt(t.bundle, t.path, 0, new BigDecimal(usd));
        }
    }

    private Replica replica(String declaredRestoreId) {
        return replica(declaredRestoreId, Clock.systemUTC());
    }

    /** A replica whose BOUNDARY reads {@code boundaryClock} (review 46: wall clocks may be skewed or stepped back). */
    @SuppressWarnings("unchecked")
    private Replica replica(String declaredRestoreId, Clock boundaryClock) {
        RateLimitProperties props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);
        props.setTpmWindowMillis(86_400_000);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ObjectProvider<RateLimitStrategyRegistry> registry = mock(ObjectProvider.class);
        when(registry.getIfAvailable()).thenReturn(new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, Clock.systemUTC())), "token-bucket"));
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redis = mock(ObjectProvider.class);
        when(redis.getIfAvailable()).thenReturn(executor);
        BudgetRecoveryBoundary boundary = new BudgetRecoveryBoundary(jdbc, tx, redis, meters, boundaryClock,
                declaredRestoreId);
        boundary.afterSingletonsInstantiated();   // what the container does before the server accepts requests
        JdbcBudgetTrustStore store = new JdbcBudgetTrustStore(jdbc, meters, Clock.systemUTC(), null, boundary);
        LimitRuleEngine engine = new LimitRuleEngine(snapshot, props, registry, redis, meters, Clock.systemUTC(),
                new PlatformCeilingRules(props), new DefaultKeyCeilingRules(
                        new dev.pointsman.gateway.tenancy.AuthProperties(null, null), new RateLimitProperties()),
                store);
        return new Replica(engine, store, boundary);
    }

    @SuppressWarnings("unchecked")
    private BudgetAttestationService attestation(Replica r) {
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redis = mock(ObjectProvider.class);
        when(redis.getIfAvailable()).thenReturn(executor);
        ObjectProvider<BudgetTrustStore> stores = mock(ObjectProvider.class);
        when(stores.getIfAvailable()).thenReturn(r.store());
        return new BudgetAttestationService(jdbc, tx, mock(AdminAuditor.class), redis, stores, new SimpleMeterRegistry(),
                mock(ObjectProvider.class));
    }

    private static Instant daysAgo(int days) {
        return Instant.now().minus(Duration.ofDays(days));
    }

    private static long boundaries() {
        return jdbc.queryForObject("select count(*) from budget_recovery_boundary", Long.class);
    }

    @BeforeEach
    void cleanStores() {
        snapshot = mock(LimitRuleSnapshot.class);
        raw.getConnectionFactory().getConnection().serverCommands().flushAll();
        jdbc.update("delete from budget_recovery_scope");
        jdbc.update("delete from budget_recovery_boundary");
        jdbc.update("delete from budget_counter_init");
        jdbc.update("delete from budget_trust");
        jdbc.update("delete from budget_fence_install");
        jdbc.update("insert into budget_fence_install (id, installed_at, redis_run_id, tags_adopted, counters_adopted) "
                + "values (1, current_timestamp, 'test', 0, 0)");
    }

    @Test
    @DisplayName("P1, DECLARED restore: the never-trusted tag is held before dispatch; a cap-level attestation exhausts it")
    void aDeclaredRestoreHoldsTheNeverTrustedTagUntilAttested() {
        Tenant p1 = new Tenant(daysAgo(2));
        Replica before = replica("");
        assertThat(before.spend(p1, "0.4").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);   // post-backup spend
        assertThat(before.spend(p1, "0.4").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        p1.restoreDatabaseFromBeforeFirstSpend();
        p1.loseRedis();

        Replica restored = replica("restore-2026-10-08-a");
        LimitRuleEngine.Count held = restored.spend(p1, "0.4");

        assertThat(held.costVerdict()).as("refused, never admitted against zero").isNotEqualTo(RuleCostVerdict.ADMIT);
        assertThat(held.fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(raw.hasKey(p1.costKey())).as("the refusal created no counter").isFalse();
        assertThat(p1.row().get("state")).isEqualTo("RECOVERING");
        assertThat(p1.row().get("recovery_id")).as("linked to its boundary").isNotNull();

        // the supported reopen: a CONSERVATIVE cap-level balance (the post-backup spend is not known)
        BudgetAttestationService.Attested reopened = attestation(restored).attest(p1.tag, 1L,
                "restore-2026-10-08-a: no evidence of post-backup spend; attested at the cap",
                Map.of(p1.costKey(), 1_000_000L));
        assertThat(reopened.generation()).isEqualTo(2);
        assertThat(restored.spend(p1, "0.01").costVerdict()).as("the period's allowance is exhausted, not regranted")
                .isEqualTo(RuleCostVerdict.REFUSE);
    }

    @Test
    @DisplayName("P1, exact attestation from evidence reopens at the evidenced balance, not at zero")
    void anExactAttestationReopensAtTheEvidencedBalance() {
        Tenant p1 = new Tenant(daysAgo(2));
        Replica before = replica("");
        before.spend(p1, "0.4");
        before.spend(p1, "0.4");
        p1.restoreDatabaseFromBeforeFirstSpend();
        p1.loseRedis();
        Replica restored = replica("restore-exact");
        assertThat(restored.spend(p1, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);

        attestation(restored).attest(p1.tag, 1L, "provider invoice lines 2026-10", Map.of(p1.costKey(), 800_000L));

        assertThat(restored.spend(p1, "0.4").costVerdict()).as("0.8 + 0.4 > 1.0").isEqualTo(RuleCostVerdict.REFUSE);
        assertThat(restored.spend(p1, "0.1").costVerdict()).as("0.8 + 0.1 <= 1.0").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(raw.opsForValue().get(p1.costKey())).isEqualTo("900000");
    }

    @Test
    @DisplayName("P1, NOT declared: a lost epoch of a previously active tag is detected before the first trusted insert")
    void anUndeclaredRestoreIsCaughtByTheCounterStoreLossOfAnotherActiveTag() {
        Tenant active = new Tenant(daysAgo(30));
        Tenant p1 = new Tenant(daysAgo(2));
        Replica before = replica("");
        before.spend(active, "0.1");                          // active before the backup: its row is in the backup
        before.spend(p1, "0.4");                              // first budgeted AFTER the backup
        before.spend(p1, "0.4");
        p1.restoreDatabaseFromBeforeFirstSpend();
        p1.loseRedis();
        active.loseRedis();                                   // the whole counter store was lost

        Replica restored = replica("");                       // the operator forgot the declaration
        LimitRuleEngine.Count held = restored.spend(p1, "0.4");

        assertThat(held.fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(p1.row().get("state")).isEqualTo("RECOVERING");
        assertThat(jdbc.queryForObject("select source from budget_recovery_boundary", String.class))
                .isEqualTo("COUNTER_STORE_LOSS");
        assertThat(restored.spend(active, "0.1").fenceReason()).as("the previously active tag fences as before")
                .isNotNull();
    }

    @Test
    @DisplayName("a tenant created AFTER the boundary starts trusted at zero: new tenants are not held")
    void aTenantCreatedAfterTheBoundaryIsNotHeld() throws Exception {
        Replica restored = replica("restore-b");
        Thread.sleep(5);
        Tenant fresh = new Tenant(Instant.now());
        assertThat(restored.spend(fresh, "0.4").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(fresh.row().get("state")).isEqualTo("TRUSTED");
    }

    @Test
    @DisplayName("no boundary (fresh install, intact database): a never-budgeted tag starts trusted, unchanged")
    void withoutABoundaryANeverBudgetedTagStartsTrusted() {
        Tenant t = new Tenant(daysAgo(10));
        Replica r = replica("");
        assertThat(r.spend(t, "0.4").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(t.row().get("state")).isEqualTo("TRUSTED");
        assertThat(boundaries()).isZero();
    }

    @Test
    @DisplayName("a tag active before the backup, Redis lost: it still fences on its missing epoch (unchanged)")
    void aPreviouslyActiveTagStillFencesOnItsMissingEpoch() {
        Tenant t = new Tenant(daysAgo(10));
        replica("").spend(t, "0.4");
        t.loseRedis();
        Replica restored = replica("restore-c");
        LimitRuleEngine.Count fenced = restored.spend(t, "0.1");
        assertThat(fenced.costVerdict()).isNotEqualTo(RuleCostVerdict.ADMIT);
        assertThat(fenced.fenceReason()).isNotNull();
        assertThat(t.row().get("state")).isEqualTo("FENCED");
    }

    @Test
    @DisplayName("restore with Redis RETAINED, declared: the never-trusted tag AND the retained trusted tag are held")
    void aDeclaredRestoreWithRedisRetained() {
        Tenant p1 = new Tenant(daysAgo(2));
        Tenant active = new Tenant(daysAgo(30));
        Replica before = replica("");
        before.spend(active, "0.1");
        before.spend(p1, "0.4");
        p1.restoreDatabaseFromBeforeFirstSpend();             // Redis keeps p1's counter (400000) and its epoch

        Replica restored = replica("restore-retained");
        assertThat(restored.spend(p1, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(p1.row().get("state")).isEqualTo("RECOVERING");
        assertThat(raw.opsForValue().get(p1.costKey())).as("the retained counter is the operator's evidence")
                .isEqualTo("400000");
        LimitRuleEngine.Count retained = restored.spend(active, "0.1");
        assertThat(retained.costVerdict()).as("Step 3 B2: under a DECLARED restore a TRUSTED row is no proof of a complete "
                + "balance; the retained tag is held until attested (it used to serve at once: M1)")
                .isNotEqualTo(RuleCostVerdict.ADMIT);
        assertThat(active.row().get("state")).isEqualTo("FENCED");
        assertThat(jdbc.queryForObject("select fence_reason from budget_trust where tag = ?", String.class, active.tag))
                .isEqualTo("declared_restore");
    }

    @Test
    @DisplayName("restart before and after: the boundary and the hold persist; the same restore id records once")
    void theBoundaryAndTheHoldSurviveRestarts() {
        Tenant p1 = new Tenant(daysAgo(2));
        replica("").spend(p1, "0.4");
        p1.restoreDatabaseFromBeforeFirstSpend();
        p1.loseRedis();
        replica("restore-d").spend(p1, "0.1");
        Replica restartedSameId = replica("restore-d");
        Replica restartedWithout = replica("");
        assertThat(boundaries()).as("one boundary per restore id").isEqualTo(1);
        assertThat(restartedSameId.spend(p1, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(restartedWithout.spend(p1, "0.1").fenceReason()).as("removing the variable reopens nothing")
                .isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
    }

    @Test
    @DisplayName("two replicas see the never-trusted tag first, concurrently: one RECOVERING row, both refuse")
    void concurrentFirstSightHoldsOnceAndRefusesBoth() throws Exception {
        Tenant p1 = new Tenant(daysAgo(2));
        replica("restore-e");   // the boundary is recorded before traffic
        Replica a = replica("restore-e");
        Replica b = replica("restore-e");
        int admitted = countAdmitted(16, i -> (i % 2 == 0 ? a : b).spend(p1, "0.1").costVerdict()
                == RuleCostVerdict.ADMIT);
        assertThat(admitted).isZero();
        assertThat(p1.row().get("state")).isEqualTo("RECOVERING");
        assertThat(raw.hasKey(p1.costKey())).isFalse();
    }

    @Test
    @DisplayName("premature reopen: a stale generation is refused, and a declared boundary cannot be closed")
    void aPrematureReopenIsRefused() {
        Tenant p1 = new Tenant(daysAgo(2));
        Replica restored = replica("restore-f");
        restored.spend(p1, "0.1");
        assertThatThrownBy(() -> attestation(restored).attest(p1.tag, 2L, "stale review", Map.of(p1.costKey(), 0L)))
                .isInstanceOf(IllegalStateException.class);
        UUID id = restored.boundary().list().get(0).id();
        assertThatThrownBy(() -> restored.boundary().close(id, "op", "the database was not restored"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("DECLARED_RESTORE");
        assertThat(restored.spend(p1, "0.1").fenceReason()).as("an already-held tag stays held")
                .isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThatThrownBy(() -> restored.boundary().close(id, "op", " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("closing a COUNTER_STORE_LOSS boundary (database intact): its members first seen later start trusted")
    void aClosedBoundaryNoLongerHoldsNewSights() {
        Tenant later = new Tenant(daysAgo(5));                 // existed when the loss boundary was recorded
        Replica r = replica("");
        UUID loss = r.boundary().record(BudgetRecoveryBoundary.Source.COUNTER_STORE_LOSS, "run-g");
        r.boundary().close(loss, "op", "counter-store loss only; database intact");
        assertThat(r.spend(later, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(later.row().get("state")).isEqualTo("TRUSTED");
    }

    @Test
    @DisplayName("unknown creation (no scope row) under an open boundary: held, never trusted at zero")
    void anUnknownCreationIsHeld() {
        Tenant noScope = new Tenant(null);
        Replica restored = replica("restore-h");
        assertThat(restored.spend(noScope, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(noScope.row().get("state")).isEqualTo("RECOVERING");
        assertThat(restored.boundary().initialState(CounterSlot.PLATFORM_TAG).state())
                .as("the platform tag has no creation time").isEqualTo("RECOVERING");
    }

    @Test
    @DisplayName("a declared restore whose boundary cannot be recorded refuses to start")
    @SuppressWarnings("unchecked")
    void aDeclaredRestoreThatCannotRecordItsBoundaryFailsStartup() {
        JdbcTemplate broken = new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/none", "x", "y"));
        BudgetRecoveryBoundary b = new BudgetRecoveryBoundary(broken, new TransactionTemplate(
                new DataSourceTransactionManager(broken.getDataSource())), mock(ObjectProvider.class),
                new SimpleMeterRegistry(), Clock.systemUTC(), "restore-i");
        assertThatThrownBy(b::afterSingletonsInstantiated).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refusing to start");
    }

    // ---- review 46, R46-1: membership, not wall clocks -----------------------------------------------------------

    @Test
    @DisplayName("R46-1: a scope that EXISTED at the boundary but is forward-dated is held (the timestamp is not trusted)")
    void aForwardDatedExistingScopeIsHeld() {
        Tenant ahead = new Tenant(Instant.now().plus(Duration.ofSeconds(60)));   // created_at ahead of the boundary clock
        Replica restored = replica("restore-r1-ahead");
        LimitRuleEngine.Count first = restored.spend(ahead, "0.1");
        assertThat(first.costVerdict()).isNotEqualTo(RuleCostVerdict.ADMIT);
        assertThat(first.fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(ahead.row().get("state")).isEqualTo("RECOVERING");
    }

    @Test
    @DisplayName("R46-1: a scope whose created_at EQUALS the boundary instant is held")
    void anEqualTimestampExistingScopeIsHeld() {
        Instant t = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        Tenant same = new Tenant(t);
        Replica restored = replica("restore-r1-equal", Clock.fixed(t, java.time.ZoneOffset.UTC));
        assertThat(restored.spend(same, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(same.row().get("state")).isEqualTo("RECOVERING");
    }

    @Test
    @DisplayName("R46-1: a boundary recorded on a clock stepped BACK still holds the scopes that existed")
    void aBackwardClockStepStillHoldsExistingScopes() {
        Tenant existing = new Tenant(Instant.now());
        Replica restored = replica("restore-r1-back", Clock.offset(Clock.systemUTC(), Duration.ofDays(-1)));
        assertThat(restored.spend(existing, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(existing.row().get("state")).isEqualTo("RECOVERING");
    }

    @Test
    @DisplayName("R46-1: a tenant genuinely created after the boundary is trusted even when its clock reads EARLIER")
    void aGenuinelyNewTenantWithAnOlderTimestampIsTrusted() {
        Replica restored = replica("restore-r1-new");                                 // boundary recorded now
        Tenant fresh = new Tenant(Instant.now().minus(Duration.ofDays(3)));            // created after it, clock behind
        assertThat(restored.spend(fresh, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(fresh.row().get("state")).isEqualTo("TRUSTED");
        assertThat(restored.boundary().list().get(0).membershipRecorded()).isTrue();
    }

    @Test
    @DisplayName("R46-1: an open boundary recorded WITHOUT membership (V61) holds every first-sight tag, even a new one")
    void aBoundaryWithoutMembershipHoldsEveryone() {
        jdbc.update("insert into budget_recovery_boundary (id, source, source_ref, boundary_at, recorded_at, "
                + "membership_recorded) values (?, 'DECLARED_RESTORE', 'pre-v62', current_timestamp, current_timestamp, "
                + "false)", UUID.randomUUID());
        Replica r = replica("");
        Tenant fresh = new Tenant(Instant.now());
        assertThat(r.spend(fresh, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
    }

    // ---- review 46, R46-2: a declared restore cannot be closed away before its members are seen -------------------

    @Test
    @DisplayName("R46-2: closing a declared boundary is refused, so a NEVER-SEEN old tenant is still held at first sight")
    void aNeverSeenOldTenantStaysProtected() {
        Tenant old = new Tenant(daysAgo(30));
        Replica restored = replica("restore-r2");
        UUID id = restored.boundary().list().get(0).id();
        assertThatThrownBy(() -> restored.boundary().close(id, "op", "all reconciled, trust me"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(restored.spend(old, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(old.row().get("state")).isEqualTo("RECOVERING");
    }

    @Test
    @DisplayName("R46-2: a restart with the SAME restore id keeps the one boundary open and its unseen members held")
    void aRestartWithTheSameIdKeepsProtection() {
        Tenant old = new Tenant(daysAgo(30));
        replica("restore-r2-same");
        Replica restarted = replica("restore-r2-same");
        assertThat(restarted.boundary().list()).hasSize(1);
        assertThat(restarted.boundary().list().get(0).closedAt()).isNull();
        assertThat(restarted.spend(old, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
    }

    @Test
    @DisplayName("R46-2: closing a counter-loss boundary leaves an open declared boundary protecting its members")
    void closingALossBoundaryLeavesTheDeclaredOneInForce() {
        Tenant old = new Tenant(daysAgo(30));
        Replica r = replica("restore-r2-both");
        UUID loss = r.boundary().record(BudgetRecoveryBoundary.Source.COUNTER_STORE_LOSS, "run-r2");
        r.boundary().close(loss, "op", "database intact");
        assertThat(r.spend(old, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
    }

    // ---- Step 3, B2: an uncertain TRUSTED budget can be fenced and corrected without editing the database ----------

    private Map<String, Object> trustRow(Tenant t) {
        return jdbc.queryForMap("select generation, state, fence_reason from budget_trust where tag = ?", t.tag);
    }

    @Test
    @DisplayName("B2: an operator fence stops a replica that has the trust CACHED, at its next request, and writes nothing")
    void anOperatorFenceStopsAReplicaWithCachedTrust() {
        Tenant t = new Tenant(daysAgo(5));
        Replica a = replica("");
        Replica b = replica("");
        assertThat(a.spend(t, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(b.spend(t, "0.1").costVerdict()).as("b now caches TRUSTED + ACTIVE").isEqualTo(RuleCostVerdict.ADMIT);
        String before = raw.opsForValue().get(t.costKey());

        BudgetAttestationService.Fenced f = attestation(a).fence(t.tag, 1L, "ticket 42: lost correction", "operator test");

        assertThat(f.changed()).isTrue();
        assertThat(f.epoch()).as("the epoch of generation 1 is now inactive").isEqualTo(1L);
        assertThat(trustRow(t)).containsEntry("state", "FENCED").containsEntry("fence_reason", "operator");
        LimitRuleEngine.Count onB = b.spend(t, "0.1");
        assertThat(onB.costVerdict()).as("refused on the replica with cached trust").isNotEqualTo(RuleCostVerdict.ADMIT);
        assertThat(onB.fenceReason()).isNotNull();
        assertThat(b.spend(t, "0.1").fenceReason()).as("and stays refused").isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(a.spend(t, "0.1").fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.UNTRUSTED);
        assertThat(raw.opsForValue().get(t.costKey())).as("the refusals wrote nothing").isEqualTo(before);
    }

    @Test
    @DisplayName("B2: after an operator fence, attestation reopens the tag at the attested (corrected) balance")
    void anOperatorFencedTagReopensAtTheAttestedBalance() {
        Tenant t = new Tenant(daysAgo(5));
        Replica r = replica("");
        r.spend(t, "0.3");
        attestation(r).fence(t.tag, 1L, "provider invoice shows 0.8 spent", null);
        attestation(r).attest(t.tag, 1L, "provider invoice 2026-10", Map.of(t.costKey(), 800_000L));
        assertThat(r.spend(t, "0.3").costVerdict()).as("0.8 + 0.3 > 1.0").isEqualTo(RuleCostVerdict.REFUSE);
        assertThat(r.spend(t, "0.2").costVerdict()).as("0.8 + 0.2 <= 1.0").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(trustRow(t)).containsEntry("state", "TRUSTED");
        assertThat(trustRow(t).get("fence_reason")).as("cleared by the attestation").isNull();
    }

    @Test
    @DisplayName("B2: a request admitted BEFORE the fence settles afterwards; what it leaves on the counter is recorded")
    void aRequestInFlightAtTheFenceSettlesAfterIt() {
        Tenant t = new Tenant(daysAgo(5));
        Replica r = replica("");
        r.spend(t, "0.1");
        LimitRuleEngine.Count inFlight = r.spend(t, "0.4");               // admitted: 0.4 reserved
        assertThat(inFlight.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        attestation(r).fence(t.tag, 1L, "x", null);
        inFlight.reconcile(0, new BigDecimal("0.3"));                      // the provider's actual: 0.3
        assertThat(raw.opsForValue().get(t.costKey())).as("the settlement adjustment of the SAME generation still applies "
                + "on a fenced (inactive) epoch: the counter holds 0.1 + the actual 0.3, so the fenced tag keeps converging")
                .isEqualTo("400000");
    }

    @Test
    @DisplayName("B2: a stale generation is refused, a repeat is idempotent, an unaffected tenant keeps serving")
    void fenceGuardsAndIsolation() {
        Tenant t = new Tenant(daysAgo(5));
        Tenant other = new Tenant(daysAgo(5));
        Replica r = replica("");
        r.spend(t, "0.1");
        r.spend(other, "0.1");
        assertThatThrownBy(() -> attestation(r).fence(t.tag, 2L, "x", null)).isInstanceOf(IllegalStateException.class);
        assertThat(trustRow(t)).as("a refused fence changed nothing").containsEntry("state", "TRUSTED");
        assertThatThrownBy(() -> attestation(r).fence(t.tag, 1L, " ", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> attestation(r).fence("no-such-tag", 1L, "x", null))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertThat(attestation(r).fence(t.tag, 1L, "x", null).changed()).isTrue();
        BudgetAttestationService.Fenced again = attestation(r).fence(t.tag, 1L, "x", null);
        assertThat(again.changed()).as("idempotent").isFalse();
        assertThat(again.epoch()).isEqualTo(1L);
        assertThat(r.spend(other, "0.1").costVerdict()).as("unaffected tenant").isEqualTo(RuleCostVerdict.ADMIT);
    }

    @Test
    @DisplayName("B2: a fence never touches a NEWER generation's epoch (an attestation that won the race)")
    void aFenceLeavesANewerGenerationsEpochAlone() {
        Tenant t = new Tenant(daysAgo(5));
        Replica r = replica("");
        r.spend(t, "0.1");
        attestation(r).fence(t.tag, 1L, "x", null);
        attestation(r).attest(t.tag, 1L, "x", Map.of(t.costKey(), 100_000L));     // generation 2, epoch active
        jdbc.update("update budget_trust set state = 'FENCED', generation = 1 where tag = ?", t.tag);   // a stale view
        BudgetAttestationService.Fenced f = attestation(r).fence(t.tag, 1L, "stale", null);
        assertThat(f.epoch()).as("generation 2's epoch is not deactivated by a generation-1 fence").isEqualTo(0L);
        assertThat(raw.opsForHash().get(LimitRuleEngine.epochKey(t.tag), "active")).isEqualTo("1");
    }

    @Test
    @DisplayName("B2: an engine fence records its reason (here: the lost epoch), so the operator sees why")
    void anEngineFenceRecordsItsReason() {
        Tenant t = new Tenant(daysAgo(5));
        Replica r = replica("");
        r.spend(t, "0.1");
        t.loseRedis();
        replica("").spend(t, "0.1");
        assertThat(trustRow(t)).containsEntry("state", "FENCED");
        assertThat(trustRow(t).get("fence_reason")).isNotNull();
    }

    @Test
    @DisplayName("LIMIT (documented): undeclared restore, Redis lost, and no previously active epoch anywhere - not detectable")
    void theDocumentedLimitWithoutADeclarationOrAnyActiveEpoch() {
        Tenant p1 = new Tenant(daysAgo(2));
        replica("").spend(p1, "0.4");
        p1.restoreDatabaseFromBeforeFirstSpend();
        p1.loseRedis();
        Replica restored = replica("");
        assertThat(restored.spend(p1, "0.4").costVerdict())
                .as("no surviving signal: this is why the declared restore id is a mandatory procedure step")
                .isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(boundaries()).isZero();
    }
}
