package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.KeyKind;

import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.identity.LimitClamp;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.identity.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice 3a — the rollup's effective sweep. Pins:
 * <ul>
 *   <li><b>M-SWEEP-MATCHES-CLAMP</b>: for every active entity across all four levels (incl. ragged chains),
 *       the rollup's {@code effective_budget_micros} equals {@link LimitClamp}'s per-entity effective. Two
 *       code paths compute effective (per-entity resolver + bulk sweep); if they diverge the ops view and
 *       the drill column disagree — the drift the whole design exists to prevent. Mutation: change the
 *       sweep's min-logic → red.</li>
 *   <li><b>M-SWEEP-RAGGED-CHAIN</b>: an org-direct user (no app) and a standalone key (no user) resolve to
 *       their REAL nearest ancestor's effective, never silently to global/uncapped. Mutation: assume every
 *       user has an app / every key has a user → their effective goes null (uncapped) → red.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "pointsman.test.context-fork=budget-rollup")
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class BudgetRollupServiceTest {

    // budget_rollup is a native-SQL, migration-defined read-model (no JPA entity), so the test runs on a
    // real Postgres with the real V20 — the same schema (incl. the NULLS-LAST indexes) production gets.
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",
                () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");   // entities validate against the real migrations
        registry.add("spring.flyway.enabled", () -> "true");               // V1–V20 build the schema
    }

    @Autowired BudgetRollupService rollup;
    @Autowired IdentityAdminService identityAdmin;
    @Autowired UsageEventRepository usageEvents;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired UserRepository users;
    @Autowired AppRepository apps;
    @Autowired OrganizationRepository orgs;
    @Autowired JdbcTemplate jdbc;

    private static final BigDecimal MICROS = new BigDecimal(1_000_000);
    private static final LimitSpec NONE = new LimitSpec(null, null, null, null, null);
    private static LimitSpec budget(String usd) { return new LimitSpec(null, null, new BigDecimal(usd), null, null); }

    private UUID orgA, appA, userWithApp, userOrgDirect;
    private UUID keyOfUser, keyStandalone, keyOrgDirect, keyOfOrgDirectUser;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        jdbc.update("delete from budget_rollup");
        apiKeys.deleteAll(); users.deleteAll(); apps.deleteAll(); orgs.deleteAll();

        // org $100 → app inherits $100 → a user caps itself to $50; plus the ragged shapes.
        orgA = identityAdmin.createOrganization("A", budget("100")).getId();
        appA = identityAdmin.createApp(orgA, "appA", NONE).getId();                 // inherit → $100
        userWithApp = identityAdmin.createUser(orgA, appA, "u1@a.dev", budget("50")).getId();   // → $50
        userOrgDirect = identityAdmin.createUser(orgA, null, "u2@a.dev", NONE).getId();          // org-direct → $100

        keyOfUser = issue(new KeySpec("k-user", userWithApp, null, null, NONE, null, null, KeyKind.SERVICE, null));      // → $50
        keyStandalone = issue(new KeySpec("k-svc", null, appA, null, NONE, null, null, KeyKind.SERVICE, null));          // app → $100
        keyOrgDirect = issue(new KeySpec("k-org", null, null, orgA, NONE, null, null, KeyKind.SERVICE, null));           // org → $100
        keyOfOrgDirectUser = issue(new KeySpec("k-u2", userOrgDirect, null, null, NONE, null, null, KeyKind.SERVICE, null)); // → $100

        // spend so every level is active (each key event carries the key's resolved chain).
        spend(keyOfUser);
        spend(keyStandalone);
        spend(keyOrgDirect);
        spend(keyOfOrgDirectUser);

        rollup.rebuild(Instant.now());
    }

    @Test
    @DisplayName("M-SWEEP-RAGGED-CHAIN: an org-direct user and a standalone key resolve to their real ancestor, not uncapped")
    void raggedChainResolvesToTheNearestPresentAncestor() {
        Map<UUID, Long> eff = effByEntity();
        // org-direct user (no app) → the ORG's $100, NOT null/uncapped
        assertThat(eff.get(userOrgDirect)).as("org-direct user inherits the org").isEqualTo(100_000_000L);
        // standalone key (no user) → the APP's $100
        assertThat(eff.get(keyStandalone)).as("standalone key inherits the app").isEqualTo(100_000_000L);
        // org-direct key (no user, no app) → the ORG's $100
        assertThat(eff.get(keyOrgDirect)).as("org-direct key inherits the org").isEqualTo(100_000_000L);
        // a key under the org-direct user → that user's $100 (which itself came from the org)
        assertThat(eff.get(keyOfOrgDirectUser)).as("key under an org-direct user").isEqualTo(100_000_000L);
        // and the capped-via-user case still tightens
        assertThat(eff.get(keyOfUser)).as("key inherits the user's $50").isEqualTo(50_000_000L);
    }

    @Test
    @DisplayName("M-SWEEP-MATCHES-CLAMP: the rollup's effective equals LimitClamp's per-entity effective for every level")
    void sweepMatchesTheResolverForEveryEntity() {
        Map<UUID, Long> eff = effByEntity();
        // resolver micros per entity, via the SAME LimitClamp the drill column uses
        assertMatches(eff, orgA, id -> identityAdmin.effectiveOrgLimits(id).budget().effective());
        assertMatches(eff, appA, id -> identityAdmin.effectiveAppLimits(id).budget().effective());
        assertMatches(eff, userWithApp, id -> identityAdmin.effectiveUserLimits(id).budget().effective());
        assertMatches(eff, userOrgDirect, id -> identityAdmin.effectiveUserLimits(id).budget().effective());
        for (UUID k : java.util.List.of(keyOfUser, keyStandalone, keyOrgDirect, keyOfOrgDirectUser)) {
            assertMatches(eff, k, id -> identityAdmin.effectiveKeyLimits(id).budget().effective());
        }
    }

    @Test
    @DisplayName("the rollup carries spend + utilization; a $10 spend against a $50 effective is 0.2")
    void spendAndUtilization() {
        Map<String, Object> row = jdbc.queryForMap(
                "select spend_micros, effective_budget_micros, utilization from budget_rollup "
                        + "where entity_type='KEY' and entity_id=?", keyOfUser);
        assertThat(((Number) row.get("spend_micros")).longValue()).isEqualTo(10_000_000L);   // $10
        assertThat(((Number) row.get("effective_budget_micros")).longValue()).isEqualTo(50_000_000L);
        assertThat(((Number) row.get("utilization")).doubleValue()).isEqualTo(0.2);           // 10/50
    }

    // ── helpers ──
    private void assertMatches(Map<UUID, Long> rollupEff, UUID id, Function<UUID, BigDecimal> resolver) {
        BigDecimal dollars = resolver.apply(id);
        Long expected = dollars == null ? null : dollars.multiply(MICROS).longValueExact();
        assertThat(rollupEff.get(id)).as("rollup effective == LimitClamp effective for %s", id).isEqualTo(expected);
    }

    private Map<UUID, Long> effByEntity() {
        Map<UUID, Long> m = new HashMap<>();
        jdbc.query("select entity_id, effective_budget_micros from budget_rollup", rs -> {
            UUID id = rs.getObject("entity_id", UUID.class);
            long v = rs.getLong("effective_budget_micros");
            m.put(id, rs.wasNull() ? null : v);
        });
        return m;
    }

    private UUID issue(KeySpec spec) {
        return identityAdmin.issueKey(spec).key().getId();
    }

    private void spend(UUID keyId) {
        ApiKey k = apiKeys.findById(keyId).orElseThrow();
        usageEvents.save(new UsageEvent(k.getOrgId(), k.getAppId(), k.getUserId(), k.getId(),
                "gpt-4o", "openai", 5, 5, 10, new BigDecimal("10.000000"), false));
    }
}
