package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.BeforeEach;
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
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",
                () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.flyway.enabled", () -> "false");
    }

    @Autowired
    UsageEventRepository usageEvents;
    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;

    private LedgerBudgetOracle oracle;

    @BeforeEach
    void setUp() {
        oracle = new LedgerBudgetOracle(usageEvents, limitRules, java.time.Clock.systemUTC());
    }

    /** A level's budget cap AS A RULE ROW - monthly calendar window, the projection's default. */
    private void seedBudgetRule(String level, UUID rowId, String budget) {
        limitRules.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId),
                        dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                        Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, rowId.toString()),
                        List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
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
        assertThat(oracle.withinBudget(bundle, "gpt-4", new BigDecimal("5.00"))).isTrue();   // 55 < 100
    }

    @Test
    void deniesWhenTheScopeSpendWouldExceedCap() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "98.00", Instant.now());

        seedBudgetRule("org", orgId, "100.00");
        IdentityBundle bundle = orgBundle(orgId);
        assertThat(oracle.withinBudget(bundle, "gpt-4", new BigDecimal("5.00"))).isFalse();   // 103 > 100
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
        assertThat(oracle.withinBudget(bundle, "gpt-4", new BigDecimal("5.00"))).isTrue();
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
        assertThat(oracle.withinBudget(bundle, "gpt-4", new BigDecimal("5.00"))).isFalse();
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
}
