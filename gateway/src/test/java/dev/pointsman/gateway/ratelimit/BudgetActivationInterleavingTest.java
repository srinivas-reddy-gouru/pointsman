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
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * THE EPOCH ACTIVATION PROTOCOL UNDER FORCED INTERLEAVINGS (budget recovery design, "Phase 1 correction: epoch
 * activation protocol"). Each replica is a separate limits engine with its OWN trust store and cache, over one shared
 * real PostgreSQL (migrated by Flyway) and one shared real Redis - the topology the 15 September soak failed on.
 *
 * <p>Interleavings are deterministic: the activator's pauses run another replica's step inline, at exactly the point
 * the design names. Nothing here sleeps or races.
 */
class BudgetActivationInterleavingTest extends AbstractRedisStrategyTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
    }

    /** A real-time clock that a test can move forward, for lease expiry. */
    static final class MovableClock extends Clock {
        final AtomicLong offset = new AtomicLong();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.now().plusMillis(offset.get());
        }
    }

    /** One gateway replica: its own engine, trust store, cache and clock. */
    record Replica(LimitRuleEngine engine, JdbcBudgetTrustStore store, MovableClock clock) { }

    private final UUID orgId = UUID.randomUUID();
    private final ScopePath path = ScopePathShadow.derive(null, orgId).path();
    private final String tag = Derivation.orgScopeId(orgId).toString();
    private final LimitWindow monthly = new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
            new CalendarAnchor(ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, 1));
    private final IdentityBundle bundle = TestBundles.bundle(UUID.randomUUID(), true, orgId, null, null,
            Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    private LimitRuleSnapshot snapshot;

    @BeforeEach
    void rule() {
        snapshot = mock(LimitRuleSnapshot.class);
        when(snapshot.rulesAt(Derivation.orgScopeId(orgId))).thenReturn(List.of(new LimitRule(
                Derivation.limitRuleId("org", "budget", orgId), Derivation.orgScopeId(orgId), Map.of(), List.of(),
                LimitAmount.COST, new BigDecimal("1"), monthly, LimitAction.BLOCK, LimitAttribute.SCOPE, null)));
    }

    @SuppressWarnings("unchecked")
    private Replica replica() {
        RateLimitProperties props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);
        props.setTpmWindowMillis(86_400_000);
        MovableClock clock = new MovableClock();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ObjectProvider<RateLimitStrategyRegistry> registry = mock(ObjectProvider.class);
        when(registry.getIfAvailable()).thenReturn(new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, clock)), "token-bucket"));
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redis = mock(ObjectProvider.class);
        when(redis.getIfAvailable()).thenReturn(executor);
        JdbcBudgetTrustStore store = new JdbcBudgetTrustStore(jdbc, meters, clock, null);
        LimitRuleEngine engine = new LimitRuleEngine(snapshot, props, registry, redis, meters, clock,
                new PlatformCeilingRules(props), new DefaultKeyCeilingRules(
                        new dev.pointsman.gateway.tenancy.AuthProperties(null, null), new RateLimitProperties()),
                store);
        return new Replica(engine, store, clock);
    }

    private LimitRuleEngine.Count spend(Replica r, String usd) {
        return r.engine().attempt(bundle, path, 0, new BigDecimal(usd));
    }

    private String costKey() {
        return CounterSlot.tagged(tag, LimitRuleEngine.KEY_PREFIX + Derivation.limitRuleId("org", "budget", orgId)
                + ":" + CalendarBucket.of(monthly, Instant.now()).id());
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("select generation, state, activation_state, activation_id from budget_trust where tag = ?",
                tag);
    }

    private void loseRedisStateOfTag() {
        raw.delete(List.of(costKey(), LimitRuleEngine.epochKey(tag), LimitRuleEngine.countersKey(tag)));
    }

    @Test
    @DisplayName("WINDOW 1 (the soak): a replica arriving mid-activation is refused transiently, never fences, then admits")
    void aReplicaArrivingMidActivationIsRefusedTransientlyThenAdmits() {
        Replica a = replica();
        Replica b = replica();
        AtomicReference<LimitRuleEngine.Count> during = new AtomicReference<>();
        a.engine().activator().pauses(new BudgetEpochActivator.Pauses() {
            @Override
            public void afterEpochWritten(String t) {
                during.set(spend(b, "0.1"));   // B arrives between A2 (epoch written) and A3 (durable ACTIVE)
            }
        });

        assertThat(spend(a, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);

        assertThat(during.get().fenceReason()).as("refused as in progress").isEqualTo(BudgetTrustStore.FenceReason.ACTIVATING);
        assertThat(row().get("state")).as("never a durable fence").isEqualTo("TRUSTED");
        LimitRuleEngine.Count after = spend(b, "0.1");
        assertThat(after.costVerdict()).as("B admits once activation completed").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(raw.opsForValue().get(costKey())).as("only the two admitted spends").isEqualTo("200000");
        assertThat(row().get("activation_state")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("WINDOW 2 (review): an activation that admitted nothing is replaced safely after Redis loss - no spend lost")
    void anActivationThatAdmittedNothingIsReplacedSafelyAfterRedisLoss() {
        Replica a = replica();
        Replica b = replica();
        Replica c = replica();
        AtomicReference<LimitRuleEngine.Count> bDuring = new AtomicReference<>();
        AtomicReference<LimitRuleEngine.Count> cDuring = new AtomicReference<>();
        a.engine().activator().pauses(new BudgetEpochActivator.Pauses() {
            @Override
            public void afterEpochWritten(String t) {
                bDuring.set(spend(b, "0.2"));                     // B tries to spend against A's unacknowledged epoch
                assertThat(raw.opsForValue().get(costKey())).as("B wrote nothing").isNull();
                loseRedisStateOfTag();                            // Redis loses the epoch
                c.clock().offset.set(BudgetEpochActivator.LEASE_MILLIS + 5_000);
                cDuring.set(spend(c, "0.1"));                     // C, after A's lease, re-activates
            }
        });

        LimitRuleEngine.Count aResult = spend(a, "0.1");

        assertThat(bDuring.get().fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.ACTIVATING);
        assertThat(cDuring.get().costVerdict()).as("C took over and admitted").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(aResult.fenceReason()).as("A's acknowledgement lost to C's claim: transient, not a fence")
                .isEqualTo(BudgetTrustStore.FenceReason.ACTIVATING);
        assertThat(row().get("state")).isEqualTo("TRUSTED");
        assertThat(raw.opsForValue().get(costKey()))
                .as("zero was the truth: B's attempt spent nothing, so only C's spend exists").isEqualTo("100000");
    }

    @Test
    @DisplayName("a superseded activator's acknowledgement fails while its successor holds the claim")
    void aSupersededActivatorCannotAcknowledgeItsSuccessorsClaim() {
        Replica a = replica();
        Replica c = replica();
        long generation = a.store().read(tag).generation();
        java.util.UUID aClaim = a.store().claimActivation(tag, generation, BudgetEpochActivator.LEASE_MILLIS)
                .orElseThrow().id();
        c.clock().offset.set(BudgetEpochActivator.LEASE_MILLIS + 5_000);
        java.util.UUID cClaim = c.store().claimActivation(tag, generation, BudgetEpochActivator.LEASE_MILLIS)
                .orElseThrow().id();   // C is past A's lease: a takeover

        assertThat(a.store().acknowledgeActivation(tag, generation, aClaim))
                .as("only the claim's owner may acknowledge").isFalse();
        assertThat(row().get("activation_state")).isEqualTo("ACTIVATING");
        assertThat(row().get("activation_id").toString()).isEqualTo(cClaim.toString());

        assertThat(c.store().acknowledgeActivation(tag, generation, cClaim)).isTrue();
        assertThat(row().get("activation_state")).isEqualTo("ACTIVE");
        assertThat(row().get("state")).isEqualTo("TRUSTED");
    }

    @Test
    @DisplayName("A STALE ACTIVATOR paused before its Redis write cannot overwrite its successor's epoch, and stands down")
    void aStaleActivatorCannotOverwriteItsSuccessorsEpoch() throws Exception {
        Replica a = replica();
        Replica b = replica();
        CountDownLatch bAcknowledged = new CountDownLatch(1);
        CountDownLatch aFinished = new CountDownLatch(1);
        AtomicReference<LimitRuleEngine.Count> bResult = new AtomicReference<>();
        AtomicReference<Throwable> bFailure = new AtomicReference<>();
        b.clock().offset.set(BudgetEpochActivator.LEASE_MILLIS + 5_000);
        b.engine().activator().pauses(new BudgetEpochActivator.Pauses() {
            @Override
            public void afterAcknowledged(String t) {
                // B claimed after A's lease, wrote its inactive epoch and recorded ACTIVE - but has not flipped it.
                bAcknowledged.countDown();
                await(aFinished);
            }
        });
        Thread bThread = Thread.ofVirtual().unstarted(() -> {
            try {
                bResult.set(spend(b, "0.1"));
            } catch (Throwable t) {
                bFailure.set(t);
            }
        });
        a.engine().activator().pauses(new BudgetEpochActivator.Pauses() {
            @Override
            public void afterClaim(String t) {
                bThread.start();   // A has claimed but not written Redis; B takes over meanwhile
                await(bAcknowledged);
            }
        });

        LimitRuleEngine.Count aResult = spend(a, "0.1");   // A resumes with its stale claim
        String epochOwner = String.valueOf(raw.opsForHash().get(LimitRuleEngine.epochKey(tag), "activation_id"));
        String durableOwner = String.valueOf(row().get("activation_id"));
        aFinished.countDown();
        bThread.join();

        assertThat(bFailure.get()).isNull();
        assertThat(epochOwner).as("A did not overwrite B's epoch").isEqualTo(durableOwner);
        assertThat(aResult.fenceReason()).as("the stale activator stands down: transient, never a fence")
                .isEqualTo(BudgetTrustStore.FenceReason.ACTIVATING);
        assertThat(bResult.get().costVerdict()).as("B completes its activation and admits").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(row().get("state")).isEqualTo("TRUSTED");
        assertThat(row().get("activation_state")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("a lost epoch after durable activation fences, on a replica with a fresh cache and one with a warm cache")
    void aLostEpochAfterDurableActivationFences() {
        Replica a = replica();
        Replica b = replica();
        assertThat(spend(a, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        loseRedisStateOfTag();

        LimitRuleEngine.Count fresh = spend(b, "0.1");
        assertThat(fresh.fenceReason()).isEqualTo(BudgetTrustStore.FenceReason.EPOCH_MISSING);
        assertThat(row().get("state")).isEqualTo("FENCED");
        assertThat(raw.hasKey(LimitRuleEngine.epochKey(tag))).as("never re-created").isFalse();
        assertThat(spend(a, "0.1").costVerdict()).as("the warm cache does not hide the fence")
                .isEqualTo(RuleCostVerdict.FENCED);
        assertThat(raw.opsForValue().get(costKey())).isNull();
    }

    @Test
    @DisplayName("an activation stopped after its epoch write is taken over after the lease, and nothing fences before")
    void anActivationStoppedAfterItsEpochWriteIsTakenOver() {
        Replica a = replica();
        Replica b = replica();
        a.engine().activator().pauses(new BudgetEpochActivator.Pauses() {
            @Override
            public void afterEpochWritten(String t) {
                throw new IllegalStateException("replica A stops here");
            }
        });
        assertThat(spend(a, "0.1").storeErrored()).as("A's request has no verdict").isTrue();
        assertThat(row().get("activation_state")).isEqualTo("ACTIVATING");

        assertThat(spend(b, "0.1").fenceReason()).as("lease live: in progress")
                .isEqualTo(BudgetTrustStore.FenceReason.ACTIVATING);
        b.clock().offset.set(BudgetEpochActivator.LEASE_MILLIS + 5_000);
        assertThat(spend(b, "0.1").costVerdict()).as("lease expired: B takes over and admits")
                .isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(row().get("state")).isEqualTo("TRUSTED");
        assertThat(raw.opsForValue().get(costKey())).isEqualTo("100000");
    }

    @Test
    @DisplayName("an activation acknowledged but not yet flipped is completed by another replica, which admits")
    void anAcknowledgedActivationIsCompletedByAnotherReplica() {
        Replica a = replica();
        Replica b = replica();
        AtomicReference<LimitRuleEngine.Count> during = new AtomicReference<>();
        a.engine().activator().pauses(new BudgetEpochActivator.Pauses() {
            @Override
            public void afterAcknowledged(String t) {
                during.set(spend(b, "0.1"));   // PostgreSQL says ACTIVE; the epoch is still inactive
            }
        });

        assertThat(spend(a, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(during.get().costVerdict()).as("B completed step A4 and admitted").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(row().get("state")).isEqualTo("TRUSTED");
        assertThat(raw.opsForValue().get(costKey())).isEqualTo("200000");
    }

    @Test
    @DisplayName("a generation opened on another replica (attestation) reloads on a stale cache instead of fencing")
    void aGenerationOpenedElsewhereReloadsInsteadOfFencing() {
        Replica x = replica();
        Replica y = replica();
        assertThat(spend(x, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(spend(y, "0.1").costVerdict()).as("Y now caches generation 1").isEqualTo(RuleCostVerdict.ADMIT);

        // What an attestation writes on X: generation 2, not yet activated, with an explicit balance; then X activates.
        jdbc.update("update budget_trust set generation = 2, state = 'TRUSTED', activation_state = 'NONE', "
                + "activation_id = null, activation_started_at = null, trusted_at = current_timestamp where tag = ?", tag);
        jdbc.update("insert into budget_counter_init (counter_key, generation, tag, bucket_id, initial_micros, basis, "
                + "evidence_ref, created_at) values (?, 2, ?, 'b', 300000, 'ATTESTED', 'test', current_timestamp)",
                costKey(), tag);
        x.store().invalidate(tag);
        assertThat(x.engine().activator().activate(executor, tag, List.of()))
                .isEqualTo(BudgetEpochActivator.Outcome.ACTIVE);

        LimitRuleEngine.Count stale = spend(y, "0.1");
        assertThat(stale.costVerdict()).as("Y reloaded generation 2 and admitted").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(row().get("state")).isEqualTo("TRUSTED");
        assertThat(((Number) row().get("generation")).longValue()).isEqualTo(2L);
        assertThat(raw.opsForValue().get(costKey())).as("the attested 0.30 plus Y's 0.10").isEqualTo("400000");
    }

    @Test
    @DisplayName("two replicas installing concurrently adopt a pre-fence counter once, and both then serve against it")
    void twoReplicasInstallingConcurrentlyAdoptOnce() throws Exception {
        raw.opsForValue().set(costKey(), "300000");   // spend recorded before the fence existed
        Replica a = replica();
        Replica b = replica();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        dev.pointsman.gateway.config.SharedJobLock lock = new dev.pointsman.gateway.config.SharedJobLock(
                jdbc.getDataSource(), meters);
        @SuppressWarnings("unchecked")
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redis = mock(ObjectProvider.class);
        when(redis.getIfAvailable()).thenReturn(executor);
        jdbc.update("delete from budget_fence_install");
        BudgetFenceInstallation first = new BudgetFenceInstallation(jdbc, redis, lock, a.store(), meters);
        BudgetFenceInstallation second = new BudgetFenceInstallation(jdbc, redis, lock, b.store(), meters);

        CountDownLatch go = new CountDownLatch(1);
        Thread t1 = Thread.ofVirtual().start(() -> { await(go); first.attempt(); });
        Thread t2 = Thread.ofVirtual().start(() -> { await(go); second.attempt(); });
        go.countDown();
        t1.join();
        t2.join();

        assertThat(jdbc.queryForObject("select count(*) from budget_fence_install", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from budget_counter_init where counter_key = ? and basis = 'INSTALL'",
                Integer.class, costKey())).as("adopted once").isEqualTo(1);
        assertThat(row().get("activation_state")).isEqualTo("ACTIVE");
        LimitRuleEngine.Count fromA = spend(a, "0.1");
        LimitRuleEngine.Count fromB = spend(b, "0.1");
        assertThat(fromA.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(fromB.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(raw.opsForValue().get(costKey())).as("the adopted 0.30 kept, plus two spends").isEqualTo("500000");
    }

    // ── batch 55, review 54 F4: the ATTESTATION's activation interval ─────────────────────────────────────────────
    //
    // An operator attestation commits generation N+1 with explicit balances, then activates it through the same
    // protocol. Between the commit and step A4 the old generation's counter still holds the OLD balance in Redis. These
    // probes are sent by other replicas - one with a warm cache of the old generation, one fresh - at the commit and at
    // every pause point of the attestation's activation, against a balance the OLD state would admit and the attested
    // state forbids. None may be admitted against the old balance; after activation the attested balance alone governs.
    // The permissive twin shows the same probes CAN admit once the attested balance allows it, so the forbidding case
    // is not passing because every probe is refused for an unrelated reason.

    private record RaceResult(List<String> duringActivation, String afterActivation, String finalCounter) { }

    private RaceResult attestUnderProbes(long attestedMicros, boolean probeBeforeTheAttestationActivates) {
        Replica x = replica();
        Replica y = replica();
        Replica z = replica();
        for (int i = 0; i < 5; i++) {
            assertThat(spend(x, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        }
        assertThat(spend(y, "0.1").costVerdict()).as("Y caches generation 1").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(raw.opsForValue().get(costKey())).isEqualTo("600000");
        // the fence, as BudgetAttestationService.fence does it: durable FENCED, then the epoch made inactive
        jdbc.update("update budget_trust set state = 'FENCED', fence_reason = 'operator' where tag = ?", tag);
        executor.evalLong(executor.longScript("lua/budget_epoch_fence.lua"), List.of(LimitRuleEngine.epochKey(tag)), "1");
        assertThat(spend(y, "0.1").costVerdict()).as("fenced: the warm cache is refused").isNotEqualTo(RuleCostVerdict.ADMIT);
        // the attestation's transaction: generation 2 TRUSTED, not activated, with its explicit balance
        jdbc.update("update budget_trust set generation = 2, state = 'TRUSTED', fence_reason = null, activation_state = 'NONE', "
                + "activation_id = null, activation_started_at = null, trusted_at = current_timestamp where tag = ?", tag);
        jdbc.update("insert into budget_counter_init (counter_key, generation, tag, bucket_id, initial_micros, basis, "
                + "evidence_ref, created_at) values (?, 2, ?, 'b', ?, 'ATTESTED', 'race test', current_timestamp)",
                costKey(), tag, attestedMicros);
        List<String> during = new java.util.ArrayList<>();
        java.util.function.Consumer<String> probe = point -> {
            for (Replica r : List.of(y, z)) {
                LimitRuleEngine.Count c = spend(r, "0.1");
                during.add(point + ":" + (r == y ? "warm" : "fresh") + ":" + c.costVerdict()
                        + ":counter=" + raw.opsForValue().get(costKey()));
            }
        };
        if (probeBeforeTheAttestationActivates) {
            probe.accept("after_commit");   // these replicas may themselves run the activation
        }
        BudgetEpochActivator attestation = new BudgetEpochActivator(x.store(), new SimpleMeterRegistry(), Clock.systemUTC());
        attestation.pauses(new BudgetEpochActivator.Pauses() {
            @Override public void afterClaim(String t) { probe.accept("after_claim"); }
            @Override public void afterEpochWritten(String t) { probe.accept("after_epoch_written"); }
            @Override public void afterAcknowledged(String t) { probe.accept("after_acknowledged"); }
        });
        x.store().invalidate(tag);
        BudgetEpochActivator.Outcome outcome = attestation.activate(executor, tag, List.of());
        assertThat(outcome).isIn(BudgetEpochActivator.Outcome.ACTIVE, BudgetEpochActivator.Outcome.IN_PROGRESS);
        assertThat(row().get("activation_state")).isEqualTo("ACTIVE");
        String after = spend(y, "0.1").costVerdict() + "/" + spend(z, "0.1").costVerdict();
        return new RaceResult(during, after, raw.opsForValue().get(costKey()));
    }

    private boolean inNewCounterSet() {
        return Boolean.TRUE.equals(raw.opsForSet().isMember(LimitRuleEngine.countersKey(tag), costKey()));
    }

    @Test
    @DisplayName("ATTESTATION RACE: a balance the attestation forbids is never spent against the old balance at any step")
    void anAttestedForbiddingBalanceIsNeverSpentAgainstTheOldOneDuringActivation() {
        RaceResult r = attestUnderProbes(950_000, false);   // old 0.60 + 0.10 fits under 1.00; attested 0.95 + 0.10 does not

        assertThat(r.duringActivation()).hasSize(6)
                .allSatisfy(p -> assertThat(p).as("never admitted, counter untouched")
                        .doesNotContain(":ADMIT:").endsWith("counter=600000"));
        assertThat(r.duringActivation()).as("claim and epoch write: refused as in progress")
                .filteredOn(p -> !p.startsWith("after_acknowledged")).allMatch(p -> p.contains(":FENCED:"));
        assertThat(r.duringActivation()).as("after the durable ACTIVE the probes complete A4 and the ATTESTED balance refuses")
                .filteredOn(p -> p.startsWith("after_acknowledged")).allMatch(p -> p.contains(":REFUSE:"));
        assertThat(r.afterActivation()).as("the attested balance governs both replicas").isEqualTo("REFUSE/REFUSE");
        assertThat(r.finalCounter()).as("a refusal installs nothing: the old value is dead data").isEqualTo("600000");
        assertThat(inNewCounterSet()).as("...outside the new generation's counter set").isFalse();
        assertThat(spend(replica(), "0.04").costVerdict()).as("quiescent: one request that fits").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(raw.opsForValue().get(costKey())).as("attested + exactly one charge").isEqualTo("990000");
        assertThat(inNewCounterSet()).isTrue();
    }

    @Test
    @DisplayName("ATTESTATION RACE: probes arriving between the commit and the attestation's own activation activate it, then obey it")
    void probesBetweenTheCommitAndTheActivationObeyTheAttestedBalance() {
        RaceResult r = attestUnderProbes(950_000, true);

        assertThat(r.duringActivation()).isNotEmpty().noneMatch(p -> p.contains(":ADMIT:"))
                .allMatch(p -> p.endsWith("counter=600000"));
        assertThat(r.afterActivation()).isEqualTo("REFUSE/REFUSE");
        assertThat(r.finalCounter()).isEqualTo("600000");
        assertThat(spend(replica(), "0.04").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(raw.opsForValue().get(costKey())).as("attested + exactly one charge").isEqualTo("990000");
    }

    @Test
    @DisplayName("ATTESTATION RACE, positive control: the same probes admit a permissive attested balance - and only after durable ACTIVE")
    void theSameProbesAdmitAgainstAPermissiveAttestedBalanceOnlyAfterDurableActivation() {
        RaceResult r = attestUnderProbes(600_000, false);

        assertThat(r.duringActivation()).filteredOn(p -> !p.startsWith("after_acknowledged"))
                .hasSize(4).allMatch(p -> p.contains(":FENCED:") && p.endsWith("counter=600000"));
        assertThat(r.duringActivation()).filteredOn(p -> p.startsWith("after_acknowledged"))
                .containsExactly("after_acknowledged:warm:ADMIT:counter=700000", "after_acknowledged:fresh:ADMIT:counter=800000");
        assertThat(r.afterActivation()).isEqualTo("ADMIT/ADMIT");
        assertThat(r.finalCounter()).as("attested 0.60 plus four admitted 0.10 charges").isEqualTo("1000000");
    }

    /**
     * Bounded, so a broken protocol fails the test instead of hanging it: a mutation that stops one replica reaching its
     * pause point would otherwise leave the other parked forever (the mutation run of 15 September stalled exactly so).
     */
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new AssertionError("interleaving did not reach its pause point within 30 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the interleaving", e);
        }
    }
}
