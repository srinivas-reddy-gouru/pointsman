package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import io.illg.gateway.tenancy.UsageEvent;
import io.illg.gateway.tenancy.UsageEventRepository;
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
 * that matter when Redis is down: the right scope, the right window, and the right under/over call.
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

    private static final long WINDOW_MS = 30L * 24 * 60 * 60 * 1000;   // a 30-day budget window

    @Autowired
    UsageEventRepository usageEvents;

    private LedgerBudgetOracle oracle;

    @BeforeEach
    void setUp() {
        RateLimitProperties props = new RateLimitProperties();
        props.setBudgetWindowMillis(WINDOW_MS);
        oracle = new LedgerBudgetOracle(usageEvents, props);
    }

    @Test
    void admitsWhenTheScopeSpendIsUnderCap() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "50.00", Instant.now());   // in-window

        IdentityBundle bundle = orgBudget(orgId, "100.00");
        assertThat(oracle.withinBudget(bundle, "gpt-4", new BigDecimal("5.00"))).isTrue();   // 55 < 100
    }

    @Test
    void deniesWhenTheScopeSpendWouldExceedCap() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "98.00", Instant.now());

        IdentityBundle bundle = orgBudget(orgId, "100.00");
        assertThat(oracle.withinBudget(bundle, "gpt-4", new BigDecimal("5.00"))).isFalse();   // 103 > 100
    }

    @Test
    void onlyCurrentWindowSpendCountsNotAllTime() {
        UUID orgId = UUID.randomUUID();
        record(orgId, null, "50.00", Instant.now());                                // in-window
        record(orgId, null, "100.00", Instant.now().minus(60, ChronoUnit.DAYS));    // prior window — must NOT count

        IdentityBundle bundle = orgBudget(orgId, "60.00");
        // in-window 50 + cost 5 = 55 < 60 → admit. Summing all history (150) would wrongly deny.
        assertThat(oracle.withinBudget(bundle, "gpt-4", new BigDecimal("5.00"))).isTrue();
    }

    @Test
    void deniesOnTheTightestExceededScopeEvenWhenABroaderScopeIsUnder() {
        UUID orgId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        record(orgId, keyId, "9.00", Instant.now());

        // key cap $10 (9 + 5 = 14 → over); org cap $1000 (well under). Must deny on the tighter key scope.
        IdentityBundle bundle = keyAndOrgBudget(keyId, orgId, "10.00", "1000.00");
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

    private static IdentityBundle orgBudget(UUID orgId, String orgBudget) {
        return io.illg.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE,
                new Limits(null, null, new BigDecimal(orgBudget), null, null),
                Map.of(), List.of());
    }

    private static IdentityBundle keyAndOrgBudget(UUID keyId, UUID orgId, String keyBudget, String orgBudget) {
        return io.illg.gateway.identity.TestBundles.bundle(keyId, true, orgId, null, null,
                new Limits(null, null, new BigDecimal(keyBudget), null, null),
                Limits.NONE, Limits.NONE,
                new Limits(null, null, new BigDecimal(orgBudget), null, null),
                Map.of(), List.of());
    }
}
