package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.LimitWindow;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A LIMIT WRITE PRODUCES A RULE AND NOTHING ELSE. Born as {@code LimitDualWriteTest}, which
 * pinned the entity-lifecycle projection keeping columns and rules in step; the columns are
 * gone, the dual-write with them, and what remains is the WRITER ITSELF: the same
 * {@link CoreProjector} limit methods, now called directly by the admin write path with the
 * requested values. The shapes these pins hold are unchanged from the projection era - one
 * derivation, one shape, and the two hazards pinned hardest still pinned:
 * CLEARING A LIMIT DELETES ITS RULE (a survivor would enforce a limit that cannot be removed),
 * and a change updates IN PLACE (never a stale twin beside a new one).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import(CoreProjector.class)
class LimitRuleWriteTest {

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
    @Autowired LimitRuleRepository rules;
    @Autowired CoreProjector writer;
    @Autowired DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        rules.deleteAll();
        // the writer needs the scopes its rules attach to
        insertScope(Derivation.orgScopeId(ORG));
        insertScope(Derivation.appScopeId(APP));
    }

    private static final UUID ORG = UUID.randomUUID();
    private static final UUID APP = UUID.randomUUID();
    private static final UUID USER = UUID.randomUUID();
    private static final UUID KEY = UUID.randomUUID();

    private void insertScope(UUID scopeId) {
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at) "
                        + "values (?, null, 'TENANT', 'test', ?, ?, 1, 'ACTIVE', now()) "
                        + "on conflict (id) do nothing",
                scopeId, "s-" + scopeId, scopeId.toString());
    }

    private List<LimitRule> rulesAt(UUID scopeId) {
        // the writer is plain JDBC beneath JPA: clear the first-level cache so every read here
        // is the DATABASE's answer, never a stale managed instance
        em.clear();
        return rules.findAll().stream().map(LimitRuleEntity::toDomain)
                .filter(r -> r.scopeId().equals(scopeId)).toList();
    }

    @Test
    @DisplayName("each level's write produces the same rule shapes the projection always did")
    void eachLevelWritesTheSameShapes() {
        writer.projectOrganizationLimits(ORG, 100, 50_000, new BigDecimal("300.5"), "WEEKLY");
        List<LimitRule> orgRules = rulesAt(Derivation.orgScopeId(ORG));
        assertThat(orgRules).as("three kinds; concurrency never had a rule form").hasSize(3);
        LimitRule budget = orgRules.stream().filter(r -> r.amount() == LimitAmount.COST)
                .findFirst().orElseThrow();
        assertThat(budget.budget()).isEqualTo(new BigDecimal("300.500000"));
        assertThat(budget.window().kind()).isEqualTo(LimitWindow.Kind.CALENDAR);
        assertThat(budget.window().unit()).isEqualTo(LimitWindow.Unit.WEEK);

        writer.projectAppLimits(APP, null, 1_000, null, null);
        assertThat(rulesAt(Derivation.appScopeId(APP)))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.TOKENS));

        writer.projectUserLimits(USER, ORG, null, 10, null, null, null);
        LimitRule userRule = rulesAt(Derivation.orgScopeId(ORG)).stream()
                .filter(r -> !r.appliesWhen().isEmpty()).findFirst().orElseThrow();
        assertThat(userRule.appliesWhen())
                .isEqualTo(Map.of(LimitAttribute.PRINCIPAL, USER.toString()));
        assertThat(userRule.countBy()).containsExactly(LimitAttribute.PRINCIPAL);

        writer.projectKeyLimits(KEY, Derivation.appScopeId(APP), APP, ORG,
                5, null, new BigDecimal("10"));
        List<LimitRule> keyRules = rulesAt(Derivation.appScopeId(APP)).stream()
                .filter(r -> !r.appliesWhen().isEmpty()).toList();
        assertThat(keyRules).hasSize(2);
        assertThat(keyRules).allSatisfy(r -> assertThat(r.appliesWhen())
                .isEqualTo(Map.of(LimitAttribute.CREDENTIAL, KEY.toString())));
        assertThat(keyRules.stream().filter(r -> r.amount() == LimitAmount.COST).findFirst().orElseThrow()
                .window().unit()).as("keys carry no window - MONTHLY").isEqualTo(LimitWindow.Unit.MONTH);
    }

    @Test
    @DisplayName("clearing a limit DELETES its rule - and leaves the others at that level alone")
    void clearingALimitDeletesItsRule() {
        writer.projectOrganizationLimits(ORG, 100, 50_000, null, null);
        assertThat(rulesAt(Derivation.orgScopeId(ORG))).hasSize(2);

        writer.projectOrganizationLimits(ORG, null, 50_000, null, null);   // null: no limit
        List<LimitRule> afterNull = rulesAt(Derivation.orgScopeId(ORG));
        assertThat(afterNull).as("the cleared limit's rule is GONE - a survivor would enforce a "
                + "limit that cannot be removed").hasSize(1);
        assertThat(afterNull.get(0).amount()).as("the neighbour is untouched").isEqualTo(LimitAmount.TOKENS);

        writer.projectOrganizationLimits(ORG, null, 0, null, null);        // zero: the other spelling
        assertThat(rulesAt(Derivation.orgScopeId(ORG))).isEmpty();
    }

    @Test
    @DisplayName("changing a limit updates IN PLACE - the rule count at that level never grows")
    void changingALimitUpdatesInPlace() {
        writer.projectOrganizationLimits(ORG, 100, null, null, null);
        assertThat(rulesAt(Derivation.orgScopeId(ORG))).hasSize(1);

        writer.projectOrganizationLimits(ORG, 200, null, null, null);

        List<LimitRule> after = rulesAt(Derivation.orgScopeId(ORG));
        assertThat(after).as("same derived identifier - updated in place, never a stale twin "
                + "beside a new one").hasSize(1);
        assertThat(after.get(0).budget()).isEqualTo(new BigDecimal("200.000000"));
        assertThat(after.get(0).id())
                .isEqualTo(Derivation.limitRuleId("org", "rpm", ORG));
    }
}
