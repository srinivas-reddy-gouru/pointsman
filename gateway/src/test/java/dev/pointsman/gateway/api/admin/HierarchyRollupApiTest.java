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
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice 3c — the drill backfill (rollup fields on the 5 list DTOs + the org-users fix). Full-stack on
 * Testcontainers PG (the rollup is a native-SQL read-model). Pins:
 *
 * <ul>
 *   <li><b>M-WINDOW-CONSISTENT</b> — a drill list and the ops view anchor to the SAME window via the shared
 *       {@link dev.pointsman.gateway.tenancy.BudgetRollupReader#latestWindow()}: their {@code rollup_as_of} and an
 *       entity's spend agree. Mutation: a wall-clock anchor in one → they diverge → red.</li>
 *   <li><b>M-BAR-DENOMINATOR carried</b> — the DTO carries the rollup's as-of {@code effective_usd} SEPARATELY
 *       from the current {@code effective_limits}, and they differ when a limit changed since the rollup.</li>
 *   <li><b>org-users limit column populated</b> — the org-users list resolves effective PER USER (batched
 *       distinct parents), so no list has a blank limit column.</li>
 *   <li><b>O(page)</b> — the query count for a 2-row page equals the count for a 20-row page (constant =
 *       zero per-row queries). The batched IN + as_of are the only rollup additions.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=hierarchy-rollup")
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class HierarchyRollupApiTest {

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

    /** Counts every {@code prepare*} across JdbcTemplate AND Hibernate — for the O(page) assertion. */
    static final AtomicInteger STMTS = new AtomicInteger();

    @TestConfiguration
    static class CountingDataSourceConfig {
        @Bean
        static BeanPostProcessor countingDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof DataSource ds && !(bean instanceof Counting)) {
                        return new Counting(ds);
                    }
                    return bean;
                }
            };
        }
    }

    static final class Counting extends DelegatingDataSource {
        Counting(DataSource target) { super(target); }
        @Override public Connection getConnection() throws java.sql.SQLException { return wrap(super.getConnection()); }
        @Override public Connection getConnection(String u, String p) throws java.sql.SQLException { return wrap(super.getConnection(u, p)); }
        private Connection wrap(Connection c) {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().startsWith("prepare")) {
                            STMTS.incrementAndGet();
                        }
                        return method.invoke(c, args);
                    });
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired IdentityAdminService identityAdmin;
    @Autowired UsageEventRepository usageEvents;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired BudgetRollupService rollup;

    private static final LimitSpec NONE = LimitSpec.NONE;
    private static LimitSpec budget(String usd) { return new LimitSpec(null, null, new BigDecimal(usd), null, null); }

    private UUID org, cappedApp, freeApp;
    private UUID keyUnderCappedApp;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        apiKeys.deleteAll();
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));

        org = identityAdmin.createOrganization("Acme", NONE).getId();
        cappedApp = identityAdmin.createApp(org, "capped", budget("100")).getId();   // clamps its users/keys to $100
        freeApp = identityAdmin.createApp(org, "free", NONE).getId();

        // users spanning DIFFERENT apps + an org-direct one (the org-users batching case)
        identityAdmin.createUser(org, cappedApp, "u-capped@acme.dev", NONE);
        identityAdmin.createUser(org, freeApp, "u-free@acme.dev", NONE);
        identityAdmin.createUser(org, null, "u-orgdirect@acme.dev", NONE);

        keyUnderCappedApp = issue(new KeySpec("svc-capped", null, cappedApp, null, NONE, null, null, KeyKind.SERVICE, null));
        spend(keyUnderCappedApp, "40");   // $40 / $100 → 40%
        rollup.rebuild(Instant.now());
    }

    // ── M-WINDOW-CONSISTENT ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-WINDOW-CONSISTENT: the drill list and the ops view show the same window (shared latestWindow)")
    void drillAndOpsAgreeOnTheWindow() {
        Map<String, Object> apps = body(get("admin", "/admin/organizations/" + org + "/apps"));
        Map<String, Object> ops = body(get("admin", "/admin/ops/spend?entity_type=APP&org=" + org));
        assertThat(apps.get("rollup_as_of")).as("both anchor to latestWindow()").isEqualTo(ops.get("rollup_as_of"));
        assertThat(apps.get("rollup_as_of")).isNotNull();
    }

    // ── the DTO carries both effectives (M-BAR-DENOMINATOR backing) ───────────────────

    @Test
    @DisplayName("the DTO carries the rollup's as-of effective separately from the current limit; they diverge after a tighten")
    void rollupEffectiveIsCarriedAndCanDiverge() {
        // before any change: rollup effective == current effective ($100, from the capped app)
        Map<String, Object> row = keyRow();
        Map<?, ?> rollupView = (Map<?, ?>) row.get("rollup");
        assertThat(rollupView).as("the key has a rollup row").isNotNull();
        assertThat(num(rollupView.get("spend_usd"))).isEqualTo(40.0);
        assertThat(num(rollupView.get("effective_usd"))).isEqualTo(100.0);   // the as-of ceiling (the app's $100)

        // tighten the KEY below its rollup effective — WITHOUT re-running the rollup
        identityAdmin.updateKeyLimits(keyUnderCappedApp, budget("50"));
        Map<String, Object> after = keyRow();
        Map<?, ?> rollupAfter = (Map<?, ?>) after.get("rollup");
        @SuppressWarnings("unchecked")
        Map<String, Object> effLimits = (Map<String, Object>) after.get("effective_limits");
        Map<?, ?> budgetView = (Map<?, ?>) effLimits.get("budget_usd");
        assertThat(num(rollupAfter.get("effective_usd"))).as("rollup effective is still the as-of $100").isEqualTo(100.0);
        assertThat(num(budgetView.get("effective"))).as("the CURRENT limit is now $50").isEqualTo(50.0);
        // the two differ → the divergence the cell discloses
        assertThat(rollupAfter.get("effective_usd")).isNotEqualTo(budgetView.get("effective"));
    }

    // ── org-users limit column populated ──────────────────────────────────────────────

    @Test
    @DisplayName("org-users: every user's limit column is resolved (batched distinct parents), never blank")
    void orgUsersEffectiveIsPopulated() {
        List<Map<String, Object>> rows = items(get("admin", "/admin/organizations/" + org + "/users?size=50"));
        assertThat(rows).hasSize(3);
        for (Map<String, Object> u : rows) {
            assertThat(u.get("effective_limits")).as("no blank limit column for %s", u.get("email")).isNotNull();
        }
        // the user under the $100-capped app is bound to $100; the org-direct + free-app users are uncapped
        Map<String, Object> capped = rows.stream().filter(u -> "u-capped@acme.dev".equals(u.get("email"))).findFirst().orElseThrow();
        assertThat(budgetEffective(capped)).isEqualTo(100.0);
        Map<String, Object> orgDirect = rows.stream().filter(u -> "u-orgdirect@acme.dev".equals(u.get("email"))).findFirst().orElseThrow();
        assertThat(budgetEffective(orgDirect)).isNull();   // org is uncapped → no ceiling
    }

    // ── O(page) ───────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("O(page): the org roster's query count is identical for a 2-row and a 20-row page (no per-row queries)")
    void queryCountIsConstantAcrossPageSize() {
        // 25 orgs so a size=20 page is full
        for (int i = 0; i < 25; i++) {
            identityAdmin.createOrganization("org-" + i, NONE);
        }
        int small = countQueries(() -> get("admin", "/admin/organizations?size=2"));
        int large = countQueries(() -> get("admin", "/admin/organizations?size=20"));
        assertThat(large).as("query count must not scale with rows on the page (2 vs 20)").isEqualTo(small);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private int countQueries(Runnable request) {
        STMTS.set(0);
        request.run();
        return STMTS.get();
    }

    private Map<String, Object> keyRow() {
        return items(get("admin", "/admin/apps/" + cappedApp + "/keys")).get(0);
    }

    private static Double budgetEffective(Map<String, Object> row) {
        @SuppressWarnings("unchecked")
        Map<String, Object> eff = (Map<String, Object>) row.get("effective_limits");
        Map<?, ?> b = (Map<?, ?>) eff.get("budget_usd");
        return b.get("effective") == null ? null : num(b.get("effective"));
    }

    private static Double num(Object o) { return o == null ? null : ((Number) o).doubleValue(); }

    private UUID issue(KeySpec spec) { return identityAdmin.issueKey(spec).key().getId(); }

    private void spend(UUID keyId, String usd) {
        ApiKey k = apiKeys.findById(keyId).orElseThrow();
        usageEvents.save(new UsageEvent(k.getOrgId(), k.getAppId(), k.getUserId(), k.getId(),
                "gpt-4o", "openai", 5, 5, 10, new BigDecimal(usd + ".000000"), false));
    }

    private ResponseEntity<Map<String, Object>> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").exchange("http://localhost:" + port + path, HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    private static Map<String, Object> body(ResponseEntity<Map<String, Object>> r) {
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(ResponseEntity<Map<String, Object>> r) {
        return (List<Map<String, Object>>) body(r).get("items");
    }
}
