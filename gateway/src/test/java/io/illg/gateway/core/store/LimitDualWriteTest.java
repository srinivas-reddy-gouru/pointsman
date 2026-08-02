package io.illg.gateway.core.store;

import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.limit.LimitWindow;
import io.illg.gateway.identity.ApiKey;
import io.illg.gateway.identity.ApiKeyRepository;
import io.illg.gateway.identity.App;
import io.illg.gateway.identity.AppRepository;
import io.illg.gateway.identity.Organization;
import io.illg.gateway.identity.OrganizationRepository;
import io.illg.gateway.identity.User;
import io.illg.gateway.identity.UserRepository;
import io.illg.gateway.tenancy.BudgetReset;
import io.illg.gateway.tenancy.CoreDualWriteListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A limit change writes both representations - V31's runtime twin, hooked at the ENTITY
 * lifecycle (the CORE-3a precedent: services are not the only writers; repositories save these
 * entities directly across dozens of test classes and any future code path), running in the same
 * transaction as the column write. STILL NOTHING READS THE RULES - the columns decide; this
 * keeps the representations in step so the shadow that follows measures the engine, not the
 * projection's age.
 *
 * <p>The hazard pinned hardest: CLEARING A LIMIT DELETES ITS RULE. A surviving rule would keep
 * enforcing a limit that cannot be removed after the flip - worse than the limit never having
 * existed, the mirror of the projection's zero-budget wall.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import({CoreProjector.class, CoreDualWriteListener.class})
class LimitDualWriteTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager em;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired UserRepository users;
    @Autowired ApiKeyRepository keys;
    @Autowired LimitRuleRepository rules;
    @Autowired DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        rules.deleteAll();
    }

    private List<LimitRule> rulesAt(java.util.UUID scopeId) {
        // the projector writes plain JDBC beneath JPA: clear the first-level cache so every
        // read here is the DATABASE's answer, never a stale managed instance
        em.clear();
        return rules.findAll().stream().map(LimitRuleEntity::toDomain)
                .filter(r -> r.scopeId().equals(scopeId)).toList();
    }

    @Test
    @DisplayName("each level's write, through the real path, produces the rule the migration would have")
    void eachLevelWritesTheRulesTheMigrationWould() {
        Organization org = new Organization("dw-org");
        org.setRpmLimit(100);
        org.setTpmLimit(50_000);
        org.setMaxBudget(new BigDecimal("300.5"));
        org.setBudgetWindow(BudgetReset.WEEKLY);
        org.setConcurrencyLimit(9);   // must write NOTHING - it does not project
        orgs.saveAndFlush(org);

        List<LimitRule> orgRules = rulesAt(Derivation.orgScopeId(org.getId()));
        assertThat(orgRules).as("three projecting kinds; concurrency never").hasSize(3);
        LimitRule budget = orgRules.stream().filter(r -> r.amount() == LimitAmount.COST)
                .findFirst().orElseThrow();
        assertThat(budget.budget()).isEqualTo(new BigDecimal("300.500000"));
        assertThat(budget.window().kind()).isEqualTo(LimitWindow.Kind.CALENDAR);
        assertThat(budget.window().unit()).isEqualTo(LimitWindow.Unit.WEEK);

        App app = new App("dw-app", org.getId());
        app.setTpmLimit(1_000);
        apps.saveAndFlush(app);
        assertThat(rulesAt(Derivation.appScopeId(app.getId())))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.TOKENS));

        User user = new User("dw@t.io", org.getId(), null);
        user.setRpmLimit(10);
        users.saveAndFlush(user);
        LimitRule userRule = rulesAt(Derivation.orgScopeId(org.getId())).stream()
                .filter(r -> !r.appliesWhen().isEmpty()).findFirst().orElseThrow();
        assertThat(userRule.appliesWhen())
                .isEqualTo(Map.of(LimitAttribute.PRINCIPAL, user.getId().toString()));
        assertThat(userRule.countBy()).containsExactly(LimitAttribute.PRINCIPAL);

        ApiKey key = new ApiKey("dw-hash", "dw-pref");
        key.setOrgId(org.getId());
        key.setAppId(app.getId());
        key.setRpmLimit(5);
        key.setMaxBudget(new BigDecimal("10"));
        keys.saveAndFlush(key);
        List<LimitRule> keyRules = rulesAt(Derivation.appScopeId(app.getId())).stream()
                .filter(r -> !r.appliesWhen().isEmpty()).toList();
        assertThat(keyRules).hasSize(2);
        assertThat(keyRules).allSatisfy(r -> assertThat(r.appliesWhen())
                .isEqualTo(Map.of(LimitAttribute.CREDENTIAL, key.getId().toString())));
        assertThat(keyRules.stream().filter(r -> r.amount() == LimitAmount.COST).findFirst().orElseThrow()
                .window().unit()).as("keys carry no budget_window - MONTHLY").isEqualTo(LimitWindow.Unit.MONTH);
    }

    @Test
    @DisplayName("a rule written at runtime and one written by the migration are THE SAME ROW")
    void runtimeAndMigrationAreIndistinguishable() throws Exception {
        Organization org = new Organization("dw-same");
        org.setRpmLimit(100);
        org.setMaxBudget(new BigDecimal("300.5"));
        org.setBudgetWindow(BudgetReset.MONTHLY);
        orgs.saveAndFlush(org);

        List<Map<String, Object>> written = rows(org);
        assertThat(written).hasSize(2);

        // wipe the runtime rows and let the MIGRATION project the same columns
        jdbc.update("delete from limit_rules");
        jdbc.execute(new String(new org.springframework.core.io.ClassPathResource(
                "db/migration/V31__project_limits_into_rules.sql").getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8));

        assertThat(rows(org))
                .as("column for column, the migration writes what the hook wrote - one derivation, "
                        + "one shape, indistinguishable")
                .isEqualTo(written);
    }

    @Test
    @DisplayName("clearing a limit DELETES its rule - and leaves the others at that level alone")
    void clearingALimitDeletesItsRule() {
        Organization org = new Organization("dw-clear");
        org.setRpmLimit(100);
        org.setTpmLimit(50_000);
        orgs.saveAndFlush(org);
        assertThat(rulesAt(Derivation.orgScopeId(org.getId()))).hasSize(2);

        org.setRpmLimit(null);            // null: no limit
        orgs.saveAndFlush(org);
        List<LimitRule> afterNull = rulesAt(Derivation.orgScopeId(org.getId()));
        assertThat(afterNull).as("the cleared limit's rule is GONE - a survivor would enforce a "
                + "limit that cannot be removed after the flip").hasSize(1);
        assertThat(afterNull.get(0).amount()).as("the neighbour is untouched").isEqualTo(LimitAmount.TOKENS);

        org.setTpmLimit(0);               // zero: the other spelling of no limit
        orgs.saveAndFlush(org);
        assertThat(rulesAt(Derivation.orgScopeId(org.getId()))).isEmpty();
    }

    @Test
    @DisplayName("changing a limit updates IN PLACE - the rule count at that level never grows")
    void changingALimitUpdatesInPlace() {
        Organization org = new Organization("dw-change");
        org.setRpmLimit(100);
        orgs.saveAndFlush(org);
        assertThat(rulesAt(Derivation.orgScopeId(org.getId()))).hasSize(1);

        org.setRpmLimit(200);
        orgs.saveAndFlush(org);

        List<LimitRule> after = rulesAt(Derivation.orgScopeId(org.getId()));
        assertThat(after).as("same derived identifier - updated in place, never a stale twin "
                + "beside a new one").hasSize(1);
        assertThat(after.get(0).budget()).isEqualTo(new BigDecimal("200.000000"));
        assertThat(after.get(0).id())
                .isEqualTo(Derivation.limitRuleId("org", "rpm", org.getId()));
    }

    private List<Map<String, Object>> rows(Organization org) {
        return jdbc.queryForList(
                "select * from limit_rules where scope_id = ? order by amount",
                Derivation.orgScopeId(org.getId()));
    }
}
