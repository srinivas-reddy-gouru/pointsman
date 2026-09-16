package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The fail-closed budget correctness of {@link LedgerBudgetOracle} on a real Postgres — the three things
 * that matter when the counter store is down: the right scope, the right window, and the right under/over
 * call. RE-HOMED since the columns retired: each cap reads from a RULE row, and the window is the rule's
 * own CALENDAR period, not a tumbling engine window.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class LedgerBudgetOracleTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",
                () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.flyway.enabled", () -> "true");
        // Short versions of the bounds application.yml ships, so the timeout tests below prove them
        // against a real server in seconds. Flyway migrates through its own connection and is unaffected.
        registry.add("spring.datasource.hikari.data-source-properties.options", () -> "-c statement_timeout=1000");
        registry.add("spring.datasource.hikari.data-source-properties.socketTimeout", () -> "3");
        registry.add("spring.datasource.hikari.data-source-properties.connectTimeout", () -> "2");
    }

    @Autowired
    UsageEventRepository usageEvents;
    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;

    private LedgerBudgetOracle oracle;

    private io.micrometer.core.instrument.simple.SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        oracle = new LedgerBudgetOracle(usageEvents, limitRules, java.time.Clock.systemUTC(), meters);
    }

    private double unanswerable() {
        var c = meters.find("pointsman.budget.oracle.unanswerable").counter();
        return c == null ? 0.0 : c.count();
    }

    /**
     * A level's budget cap AS THE PROJECTOR ACTUALLY WRITES IT.
     *
     * <p>This helper used to put EVERY level at the root scope with an applies_when naming
     * CREDENTIAL, which is not a shape {@code CoreProjector} produces for any level. It passed
     * regardless, because the oracle looked rules up by a derived id and never read the scope or
     * the applies_when at all. So the fixture could be wrong in the same direction as the code
     * and the suite stayed green - which is how KI-6 survived a complete-looking test class.
     *
     * <p>The real shapes: org and app attach at their own scope with no applies_when; a user's
     * attaches at their org's scope pinning the principal; a key's attaches at the credential
     * scope pinning the credential.
     */
    private void seedBudgetRule(String level, UUID rowId, String budget) {
        UUID scope;
        Map<dev.pointsman.gateway.core.limit.LimitAttribute, String> appliesWhen;
        List<dev.pointsman.gateway.core.limit.LimitAttribute> countBy;
        switch (level) {
            case "org" -> {
                scope = dev.pointsman.gateway.core.store.Derivation.orgScopeId(rowId);
                appliesWhen = Map.of();
                countBy = List.of();
            }
            case "app" -> {
                scope = dev.pointsman.gateway.core.store.Derivation.appScopeId(rowId);
                appliesWhen = Map.of();
                countBy = List.of();
            }
            case "key" -> {
                scope = dev.pointsman.gateway.core.store.Derivation.rootScopeId();
                appliesWhen = Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL,
                        rowId.toString());
                countBy = List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL);
            }
            default -> throw new IllegalArgumentException("unhandled level " + level);
        }
        limitRules.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId),
                        scope, appliesWhen, countBy,
                        dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal(budget),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MONTH,
                                new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                        java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, 1)),
                        dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
    }

    @Test
    void admitsWhenTheScopeSpendIsUnderCap() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "50.00", Instant.now());   // in-window

        seedBudgetRule("org", orgId, "100.00");
        IdentityBundle bundle = orgBundle(orgId);
        assertThat(oracle.withinBudget(bundle, mirrorPath(bundle), "gpt-4", new BigDecimal("5.00"))).isTrue();   // 55 < 100
    }

    @Test
    void deniesWhenTheScopeSpendWouldExceedCap() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "98.00", Instant.now());

        seedBudgetRule("org", orgId, "100.00");
        IdentityBundle bundle = orgBundle(orgId);
        assertThat(oracle.withinBudget(bundle, mirrorPath(bundle), "gpt-4", new BigDecimal("5.00"))).isFalse();   // 103 > 100
    }

    @Test
    void onlyCurrentWindowSpendCountsNotAllTime() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "50.00", Instant.now());                                // in-window
        record(orgId, null, "100.00", Instant.now().minus(60, ChronoUnit.DAYS));    // prior window — must NOT count

        seedBudgetRule("org", orgId, "60.00");
        IdentityBundle bundle = orgBundle(orgId);
        // in-PERIOD 50 + cost 5 = 55 < 60 → admit (the rule's own calendar month bounds the
        // sum). Summing all history (150) would wrongly deny.
        assertThat(oracle.withinBudget(bundle, mirrorPath(bundle), "gpt-4", new BigDecimal("5.00"))).isTrue();
    }

    @Test
    void deniesOnTheTightestExceededScopeEvenWhenABroaderScopeIsUnder() {
        UUID orgId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        record(orgId, keyId, "9.00", Instant.now());

        // key cap $10 (9 + 5 = 14 → over); org cap $1000 (well under). Must deny on the tighter key scope.
        seedBudgetRule("key", keyId, "10.00");
        seedBudgetRule("org", orgId, "1000.00");
        IdentityBundle bundle = keyAndOrgBundle(keyId, orgId);
        assertThat(oracle.withinBudget(bundle, mirrorPath(bundle), "gpt-4", new BigDecimal("5.00"))).isFalse();
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    /** Records a billable event at {@code at} (reflection sets the otherwise-now-only created_at). */
    private void record(UUID orgId, UUID apiKeyId, String costUsd, Instant at) {
        UsageEvent event = new UsageEvent(orgId, null, null, apiKeyId, "gpt-4", "openai",
                0, 0, 0, new BigDecimal(costUsd), false);
        ReflectionTestUtils.setField(event, "createdAt", at);
        usageEvents.saveAndFlush(event);
    }

    private static IdentityBundle orgBundle(UUID orgId) {
        return dev.pointsman.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private static IdentityBundle keyAndOrgBundle(UUID keyId, UUID orgId) {
        return dev.pointsman.gateway.identity.TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    /**
     * The rules API's own shape: a random id, at the org's scope, with no applies_when. Before
     * KI-6 was fixed this returned true - the oracle looked rules up by a DERIVED id that only
     * CoreProjector writes, so a budget set through the documented door was invisible to it and a
     * tenant spent without limit for the whole of a Redis outage.
     */
    private void seedRulesDoorBudget(UUID scopeId, String budget) {
        limitRules.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        UUID.randomUUID(),                    // NOT Derivation.limitRuleId(...)
                        scopeId, Map.of(), List.of(),
                        dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal(budget),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MONTH,
                                new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                        java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, 1)),
                        dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
    }

    @Test
    @DisplayName("M-KI6-RULES-DOOR-BUDGET-ENFORCED: an org budget from the rules API refuses over cap")
    void aBudgetSetThroughTheRulesApiIsEnforcedDuringAnOutage() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "500.00", Instant.now());
        seedRulesDoorBudget(dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId), "100.00");

        assertThat(oracle.withinBudget(orgBundle(orgId), mirrorPath(orgBundle(orgId)), "gpt-4", new BigDecimal("5.00")))
                .as("500 already spent against a 100 cap: the ledger can answer for an org, so "
                        + "there is no excuse for admitting - and admitting is what it did")
                .isFalse();
    }

    @Test
    @DisplayName("and the same budget still admits while under its cap")
    void aBudgetSetThroughTheRulesApiStillAdmitsUnderCap() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "50.00", Instant.now());
        seedRulesDoorBudget(dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId), "100.00");

        assertThat(oracle.withinBudget(orgBundle(orgId), mirrorPath(orgBundle(orgId)), "gpt-4", new BigDecimal("5.00")))
                .as("the fix must not turn the oracle into a wall").isTrue();
    }

    /**
     * THE TOTAL BUDGET FOR ONE ADVISORY READ, which is a different bound from the per-query timeout on the spend
     * sums and is the one an operator controls. Four caps mean four queries, so a one-second per-query ceiling
     * still permits a multi-second advisory operation - and this read is best-effort (a 402 body, the
     * affordability filter), never the gate, so it gives up rather than spending more of the connection pool.
     *
     * <p>Written because a mutation disabling the deadline SURVIVED the rest of the suite: the budget was
     * validated and defaulted, but nothing asserted it ever fired.
     */
    @Test
    @DisplayName("an exhausted advisory budget returns no balance rather than finishing the read, and is counted")
    void anExhaustedAdvisoryBudgetReturnsNoBalance() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "60.00", Instant.now());
        seedBudgetRule("org", orgId, "100.00");

        // A CONTROLLED CLOCK, not a race against the machine. The first version gave the oracle a 1 ms budget and
        // relied on a real Postgres round trip taking longer than that - true on this host, but a timing
        // assumption, not a decision test. This advances the clock past the budget deterministically: the read
        // must give up whatever the hardware does. (Real cancellation and connection release are a different
        // question, and this does not speak to them.)
        java.util.concurrent.atomic.AtomicLong nanos = new java.util.concurrent.atomic.AtomicLong();
        LedgerBudgetOracle bounded = new LedgerBudgetOracle(usageEvents, limitRules, java.time.Clock.systemUTC(),
                meters, 50L, () -> nanos.getAndAdd(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(40)));

        assertThat(bounded.tightestRemaining(orgBundle(orgId), mirrorPath(orgBundle(orgId))))
                .as("an advisory balance is optional; an unbounded one is not")
                .isEmpty();
        assertThat(meters.find(LedgerBudgetOracle.BUDGET_EXCEEDED).counter())
                .as("giving up is counted, never silent")
                .isNotNull();
        assertThat(meters.find(LedgerBudgetOracle.BUDGET_EXCEEDED).counter().count()).isEqualTo(1.0);
    }

    /**
     * THE CHECK BEFORE RETURNING, which the test above never reaches: with a fixed increment the in-loop check
     * fires first, so a sum that starts inside the budget and finishes outside it was free to hand back a balance.
     * A scripted clock puts the read exactly there - inside the budget when the sum starts, past it when the sum
     * returns.
     *
     * <p>The fallback reading is 0, deliberately: if this fixture ever resolves more caps than the script expects,
     * the extra readings look EARLY, the oracle answers a value, and the test fails. An assumption about call
     * counts should break the test, not quietly satisfy it.
     */
    @Test
    @DisplayName("a sum that finishes after the budget hands back nothing, rather than a balance it did not buy")
    void aLateFinalSumReturnsNoBalance() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "60.00", Instant.now());
        seedBudgetRule("org", orgId, "100.00");

        java.util.Iterator<Long> readings = List.of(
                0L,                                                          // deadline = 0 + 100 ms
                java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10),      // before the sum: inside the budget
                java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500))     // after the sum: well past it
                .iterator();
        LedgerBudgetOracle bounded = new LedgerBudgetOracle(usageEvents, limitRules, java.time.Clock.systemUTC(),
                meters, 100L, () -> readings.hasNext() ? readings.next() : 0L);

        assertThat(bounded.tightestRemaining(orgBundle(orgId), mirrorPath(orgBundle(orgId))))
                .as("the unbounded oracle answers 40.00 for this same fixture")
                .isEmpty();
        assertThat(meters.find(LedgerBudgetOracle.BUDGET_EXCEEDED).counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("the tightest-remaining surface sees the rules-door budget too")
    void tightestRemainingSeesTheRulesDoorBudget() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "60.00", Instant.now());
        seedRulesDoorBudget(dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId), "100.00");

        assertThat(oracle.tightestRemaining(orgBundle(orgId), mirrorPath(orgBundle(orgId))))
                .as("both consumers went through the broken lookup, so both had to be fixed")
                .hasValueSatisfying(v -> assertThat(v).isEqualByComparingTo("40.00"));
    }

    /** The path the CONTROLLER hands the oracle flag-off: the chain-derived mirror. */
    private static dev.pointsman.gateway.core.scope.ScopePath mirrorPath(IdentityBundle b) {
        return dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(b.appId(), b.orgId()).path();
    }

    // -- the seam pin: the oracle reads the path it is GIVEN, never the bundle's stored one --

    /** A bundle homed at a deep authored scope, its resolvedPath carrying that home. */
    private static IdentityBundle deepHomedBundle(UUID keyId, UUID orgId,
            dev.pointsman.gateway.core.scope.ScopePath deep) {
        return new IdentityBundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE,
                null, null, null, null, null, null, null, null, null, null, null,
                deep.target().id(), deep);
    }

    private record DeepWorld(IdentityBundle bundle,
                             dev.pointsman.gateway.core.scope.ScopePath deepPath,
                             dev.pointsman.gateway.core.scope.ScopePath mirror) { }

    /** A deep GROUP under the org's tenant, a $1 cost cap AT that scope, $2 already spent. */
    private DeepWorld deepWorldOverCap() {
        UUID orgId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        UUID deepScope = UUID.randomUUID();
        var root = new dev.pointsman.gateway.core.scope.ScopeRef(
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                dev.pointsman.gateway.core.scope.ScopeRef.Kind.PLATFORM);
        var tenant = new dev.pointsman.gateway.core.scope.ScopeRef(
                dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId),
                dev.pointsman.gateway.core.scope.ScopeRef.Kind.TENANT);
        var deep = new dev.pointsman.gateway.core.scope.ScopeRef(
                deepScope, dev.pointsman.gateway.core.scope.ScopeRef.Kind.GROUP);
        var deepPath = new dev.pointsman.gateway.core.scope.ScopePath(List.of(deep, tenant, root));
        var mirror = new dev.pointsman.gateway.core.scope.ScopePath(List.of(tenant, root));

        limitRules.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        UUID.randomUUID(), deepScope, Map.of(), List.of(),
                        dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal("1.00"),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MONTH,
                                new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                        java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, 1)),
                        dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        record(orgId, keyId, "2.00", Instant.now());   // already over the deep cap
        return new DeepWorld(deepHomedBundle(keyId, orgId, deepPath), deepPath, mirror);
    }

    /**
     * THE SEAM PIN. The oracle must walk the path it is GIVEN - the one the controller
     * resolved under the flag, the same one the engine walked - never the bundle's stored
     * path. Establishing this pin corrected the finding that motivated it: a deep-scope cost
     * cap is UNANSWERABLE to the ledger (usage_events carries the identity chain only), so
     * the pre-fix oracle never half-enforced it - it walked the stored path, found the deep
     * counter, failed to answer for it, and SKIPPED it while incrementing the unanswerable
     * counter. So the observable is the counter: handed the mirror path, the oracle must not
     * even SEE the deep counter, and unanswerable must stay untouched. Red against the
     * pre-fix bundle-first read, which ticked it on every call for a deep-homed credential.
     */
    @Test
    void theMirrorPathNeverShowsTheOracleADeepCounter() {
        DeepWorld w = deepWorldOverCap();
        assertThat(oracle.withinBudget(w.bundle(), w.mirror(), "gpt-4", new BigDecimal("0.10")))
                .as("no cost cap on the mirror path - admit").isTrue();
        assertThat(oracle.tightestRemaining(w.bundle(), w.mirror())).isEmpty();
        assertThat(unanswerable())
                .as("the deep counter must not have been seen at all - a tick here means the "
                        + "oracle read the bundle's stored path, not the given one")
                .isZero();
    }

    /**
     * The counterpart, and the residual gap pinned as counted-not-silent: handed the deep
     * path (the flag-on shape), the oracle SEES the deep cap, cannot answer for it from a
     * ledger with no scope column, skips it, and says so on the unanswerable counter. The
     * skip is KI-6's recorded residual; this pin keeps it a number rather than a silence.
     */
    @Test
    void theDeepPathShowsTheCapAndCountsItUnanswerable() {
        DeepWorld w = deepWorldOverCap();
        assertThat(oracle.withinBudget(w.bundle(), w.deepPath(), "gpt-4", new BigDecimal("0.10")))
                .as("unanswerable caps are skipped, not enforced - admit").isTrue();
        assertThat(unanswerable())
                .as("the skip must be counted").isEqualTo(1.0);
    }

    // ── G10 (September 2026 review, ruling R9): soft admits, strict refuses ──────────────
    // The oracle's own half. withinBudget() is UNCHANGED and so is the test above that pins it;
    // what is new is that the oracle can now say whether it was able to ANSWER, which is the
    // difference between "you are under your cap" and "no cap I can read says you are over".

    @Test
    void proveSeparatesUnderTheCapFromCouldNotTell() {
        DeepWorld w = deepWorldOverCap();
        BudgetOracle.Proof proof = oracle.prove(w.bundle(), w.deepPath(), "gpt-4", new BigDecimal("0.10"));

        assertThat(proof.withinAnswerable())
                .as("nothing the ledger could read was over its ceiling - which is what withinBudget returns")
                .isTrue();
        assertThat(proof.unanswerable())
                .as("the authored deep scope's cap has no ledger query behind it")
                .isEqualTo(1);
        assertThat(proof.proved())
                .as("so the spend is NOT proved: soft admits on this, strict refuses on this")
                .isFalse();
        assertThat(oracle.withinBudget(w.bundle(), w.deepPath(), "gpt-4", new BigDecimal("0.10")))
                .as("the pre-existing contract is untouched")
                .isTrue();
    }

    @Test
    void anIdentityWithNoCapAtAllIsProved() {
        // The bound that makes deny shippable as a default: a request nobody put a budget on is
        // not refused during an outage, because there is nothing about it that cannot be proved.
        IdentityBundle bare = TestBundles.expiringAt(null);
        BudgetOracle.Proof proof = oracle.prove(bare, null, "gpt-4", new BigDecimal("0.10"));
        assertThat(proof.unanswerable()).isZero();
        assertThat(proof.proved()).as("no cap applies, so there is nothing to prove").isTrue();
    }

    // -- bounded database calls (dependency-outage drill, 2026-09-14) --
    // The drill found a request holding a pooled connection could wait on a stalled or blackholed
    // server with no deadline. These run outside the test transaction so each call takes its own
    // pooled connection, the way the request path does.

    @Test
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    @DisplayName("a lock-blocked read is cancelled by statement_timeout and classified as unavailability")
    void aLockBlockedReadIsCancelledByTheStatementTimeout() throws Exception {
        UUID orgId = UUID.randomUUID();
        seedRulesDoorBudget(dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId), "100.00");
        try (var holder = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            holder.setAutoCommit(false);
            try (var statement = holder.createStatement()) {
                statement.execute("lock table limit_rules in access exclusive mode");
            }
            long started = System.nanoTime();
            Throwable failure = org.assertj.core.api.Assertions.catchThrowable(
                    () -> oracle.tightestRemaining(orgBundle(orgId), mirrorPath(orgBundle(orgId))));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            holder.rollback();

            assertThat(failure).as("the read must fail rather than wait for the lock holder").isNotNull();
            assertThat(dev.pointsman.gateway.exception.DatabaseUnavailability.isUnavailable(failure))
                    .as("a cancelled statement is unavailability, not a defect: %s", failure).isTrue();
            assertThat(elapsedMillis)
                    .as("ended by the 1 s statement timeout, before the 3 s socket timeout")
                    .isLessThan(2_500);
        }
    }

    @Test
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    @DisplayName("a server that stops answering ends the read within the connection and socket timeouts")
    void aStalledServerEndsTheReadWithinItsTimeouts() {
        UUID orgId = UUID.randomUUID();
        seedRulesDoorBudget(dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId), "100.00");
        oracle.tightestRemaining(orgBundle(orgId), mirrorPath(orgBundle(orgId)));   // a warm pooled connection exists

        var docker = POSTGRES.getDockerClient();
        docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            long started = System.nanoTime();
            Throwable failure = org.assertj.core.api.Assertions.catchThrowable(
                    () -> oracle.tightestRemaining(orgBundle(orgId), mirrorPath(orgBundle(orgId))));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

            assertThat(failure).as("a paused server must not hold the caller forever").isNotNull();
            assertThat(dev.pointsman.gateway.exception.DatabaseUnavailability.isUnavailable(failure))
                    .as("a stalled server is unavailability, not a defect: %s", failure).isTrue();
            assertThat(elapsedMillis)
                    .as("bounded by the 2 s acquisition timeout or the 3 s socket timeout, with margin")
                    .isLessThan(10_000);
        } finally {
            docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }
    }
}
