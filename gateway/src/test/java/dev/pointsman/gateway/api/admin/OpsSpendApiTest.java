package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.KeyKind;

import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.BudgetRollupService;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice 3b — {@code GET /admin/ops/spend}, the flat "Budget usage" ops view. Runs full-stack (RANDOM_PORT
 * + basic auth) on Testcontainers Postgres, because {@code budget_rollup} is a native-SQL, migration-defined
 * read-model (no JPA entity) — the H2 fast path can't create it. Pins:
 *
 * <ul>
 *   <li><b>M-CROSS-ORG-ISOLATION</b> — a TENANT_ADMIN / VIEWER sees ONLY their own org's rows; the org
 *       filter is server-injected from the principal, so a client-supplied {@code ?org=} pointing at a
 *       foreign org is ignored. Mutation: {@code resolveOrgScope} honors the client org for a non-ADMIN →
 *       the foreign org's rows appear → red.</li>
 *   <li><b>M-INDEXED-FILTERS-ONLY</b> — only the index-backed filters/sorts are honored; an unknown
 *       {@code sort}/{@code filter} falls to the safe default (never a 500, never an arbitrary ORDER BY).
 *       Mutation: drop the whitelist and pass the raw value through → a bogus sort errors / reorders → red.</li>
 *   <li><b>the effective/uncapped data contract</b> behind M-BAR-NO-FAKE-ZERO — an uncapped entity carries
 *       {@code effective_usd == null} and {@code utilization == null} (the FE renders no bar for it).</li>
 * </ul>
 *
 * <p>The O(1) freshness read (M-AS-OF-O1) and the batched-IN lookup are proven by EXPLAIN on the 100k-row
 * probe, not here (Postgres picks a seq scan on a tiny test table) — this pins the correctness contract.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=ops-spend")
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class OpsSpendApiTest {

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
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
    }

    @LocalServerPort int port;

    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired IdentityAdminService identityAdmin;
    @Autowired UsageEventRepository usageEvents;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired BudgetRollupService rollup;
    @Autowired JdbcTemplate jdbc;

    private static final LimitSpec NONE = LimitSpec.NONE;
    private static LimitSpec budget(String usd) { return new LimitSpec(null, null, new BigDecimal(usd), null, null); }

    private UUID orgA, orgB, appA, appB;
    private UUID keyOver, keyNear, keyUnder, keyUncapped, keyNearB;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        jdbc.update("delete from budget_rollup");
        apiKeys.deleteAll();
        accounts.deleteAll();

        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));

        // Both orgs uncapped, so an uncapped key can live under A (an org-capped A would clamp every child).
        orgA = identityAdmin.createOrganization("Alpha", NONE).getId();
        orgB = identityAdmin.createOrganization("Beta", NONE).getId();
        appA = identityAdmin.createApp(orgA, "A-app", NONE).getId();
        appB = identityAdmin.createApp(orgB, "B-app", NONE).getId();

        accounts.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));
        accounts.save(new AdminAccount("viewerA", passwordEncoder.encode("pw"), Role.VIEWER, orgA));

        // Org A: a full spread across the bands (so a broken filter mapping is observable), all under a $300
        // key cap, plus one genuinely uncapped key ($92, no cap anywhere).
        keyOver = issue(new KeySpec("billing-prod", null, appA, null, budget("300"), null, null, KeyKind.SERVICE, null));   // 113%
        keyNear = issue(new KeySpec("payments-api", null, appA, null, budget("300"), null, null, KeyKind.SERVICE, null));   // 86%
        keyUnder = issue(new KeySpec("mobile-ios", null, appA, null, budget("300"), null, null, KeyKind.SERVICE, null));    // 16%
        keyUncapped = issue(new KeySpec("data-export", null, appA, null, NONE, null, null, KeyKind.SERVICE, null));         // uncapped
        // Org B: a near-budget key ($258 / $300 → 86%) — the cross-tenant row tenantA must NOT see.
        keyNearB = issue(new KeySpec("checkout-svc", null, appB, null, budget("300"), null, null, KeyKind.SERVICE, null));

        spend(keyOver, "340");
        spend(keyNear, "258");
        spend(keyUnder, "47");
        spend(keyUncapped, "92");
        spend(keyNearB, "258");

        rollup.rebuild(Instant.now());
    }

    // ── M-CROSS-ORG-ISOLATION ──────────────────────────────────────────────────────

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a TENANT_ADMIN sees only their org — a foreign ?org= is ignored")
    void tenantSeesOnlyOwnOrgEvenWhenAskingForAnother() {
        List<Map<String, Object>> ownRows = rows(get("tenantA", "/admin/ops/spend?entity_type=KEY"));
        assertThat(orgIds(ownRows)).containsOnly(orgA.toString());
        assertThat(names(ownRows)).contains("billing-prod", "payments-api", "mobile-ios", "data-export")
                .doesNotContain("checkout-svc");

        // tenantA explicitly asking for org B → STILL only org A (client org ignored, server-injected)
        List<Map<String, Object>> spoofed = rows(get("tenantA", "/admin/ops/spend?entity_type=KEY&org=" + orgB));
        assertThat(orgIds(spoofed)).as("client-supplied foreign org must be ignored").containsOnly(orgA.toString());
        assertThat(names(spoofed)).doesNotContain("checkout-svc");
    }

    @Test
    @DisplayName("VIEWER is granted the same org-scoped read (mirrors ObserveAnalyticsController)")
    void viewerReadsOwnOrg() {
        ResponseEntity<Map<String, Object>> r = get("viewerA", "/admin/ops/spend?entity_type=KEY");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orgIds(rows(r))).containsOnly(orgA.toString());
    }

    @Test
    @DisplayName("an ADMIN reads cross-tenant, and narrows with an explicit ?org=")
    void adminCrossTenantAndScoped() {
        List<Map<String, Object>> all = rows(get("admin", "/admin/ops/spend?entity_type=KEY"));
        assertThat(orgIds(all)).contains(orgA.toString(), orgB.toString());   // operator sees every tenant

        List<Map<String, Object>> justB = rows(get("admin", "/admin/ops/spend?entity_type=KEY&org=" + orgB));
        assertThat(orgIds(justB)).containsOnly(orgB.toString());
        assertThat(names(justB)).containsExactly("checkout-svc");
    }

    // ── M-INDEXED-FILTERS-ONLY ──────────────────────────────────────────────────────

    @Test
    @DisplayName("M-INDEXED-FILTERS-ONLY: filters map to indexed predicates; over/near/uncapped select correctly")
    void filtersAreTheIndexedSet() {
        assertThat(names(rows(get("tenantA", "/admin/ops/spend?entity_type=KEY&filter=over"))))
                .containsExactly("billing-prod");                          // utilization >= 1 (excludes the 86% row)
        assertThat(names(rows(get("tenantA", "/admin/ops/spend?entity_type=KEY&filter=near"))))
                .containsExactlyInAnyOrder("billing-prod", "payments-api"); // >= 0.8 (over is "at or near"), excludes 16%
        assertThat(names(rows(get("tenantA", "/admin/ops/spend?entity_type=KEY&filter=uncapped"))))
                .containsExactly("data-export");                          // effective is null
        // an UNKNOWN filter falls back to "all" (safe default) — never a 500, never injected
        ResponseEntity<Map<String, Object>> bogus = get("tenantA", "/admin/ops/spend?entity_type=KEY&filter=DROP");
        assertThat(bogus.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(names(rows(bogus))).contains("billing-prod", "data-export");
    }

    @Test
    @DisplayName("sorts map to indexed orderings; an unknown sort falls back to the utilization default")
    void sortsAreWhitelisted() {
        List<String> bySpend = names(rows(get("tenantA", "/admin/ops/spend?entity_type=KEY&sort=spend")));
        assertThat(bySpend.indexOf("billing-prod")).isLessThan(bySpend.indexOf("data-export"));  // $340 before $92
        assertThat(get("tenantA", "/admin/ops/spend?entity_type=KEY&sort=1;drop").getStatusCode())
                .isEqualTo(HttpStatus.OK);   // unknown sort → util default, not an error / injection
    }

    // ── the bar's data contract (M-BAR-NO-FAKE-ZERO backing) + search + freshness ─────

    @Test
    @DisplayName("uncapped rows carry null effective + null utilization (the FE renders no bar)")
    void uncappedHasNoEffective() {
        Map<String, Object> uncapped = rows(get("tenantA", "/admin/ops/spend?entity_type=KEY&filter=uncapped")).get(0);
        assertThat(uncapped.get("effective_usd")).isNull();
        assertThat(uncapped.get("utilization")).isNull();
        assertThat(uncapped.get("name")).isEqualTo("data-export");
    }

    @Test
    @DisplayName("search is an exact entity-id match; a non-uuid search returns no rows (never a table scan)")
    void searchIsExactId() {
        assertThat(names(rows(get("tenantA", "/admin/ops/spend?entity_type=KEY&search=" + keyOver))))
                .containsExactly("billing-prod");
        ResponseEntity<Map<String, Object>> notUuid = get("tenantA", "/admin/ops/spend?entity_type=KEY&search=billing");
        assertThat(notUuid.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rows(notUuid)).isEmpty();
    }

    @Test
    @DisplayName("the page carries a rollup_as_of; it is the same across entity types (one sweep, one timestamp)")
    void rollupAsOfIsPresentAndUniform() {
        Object asOfKeys = get("admin", "/admin/ops/spend?entity_type=KEY").getBody().get("rollup_as_of");
        Object asOfOrgs = get("admin", "/admin/ops/spend?entity_type=ORG").getBody().get("rollup_as_of");
        assertThat(asOfKeys).isNotNull();
        assertThat(asOfOrgs).isEqualTo(asOfKeys);   // the O(1) freshness read relies on this uniformity
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private UUID issue(KeySpec spec) {
        return identityAdmin.issueKey(spec).key().getId();
    }

    private void spend(UUID keyId, String usd) {
        ApiKey k = apiKeys.findById(keyId).orElseThrow();
        usageEvents.save(new UsageEvent(k.getOrgId(), k.getAppId(), k.getUserId(), k.getId(),
                "gpt-4o", "openai", 5, 5, 10, new BigDecimal(usd + ".000000"), false));
    }

    private ResponseEntity<Map<String, Object>> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").exchange(url(path), HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(ResponseEntity<Map<String, Object>> r) {
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private static List<String> names(List<Map<String, Object>> rows) {
        return rows.stream().map(m -> (String) m.get("name")).toList();
    }

    private static List<String> orgIds(List<Map<String, Object>> rows) {
        return rows.stream().map(m -> (String) m.get("org_id")).distinct().toList();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
