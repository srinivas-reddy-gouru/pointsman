package io.illg.gateway.core.store;

import io.illg.gateway.core.limit.CalendarAnchor;
import io.illg.gateway.core.limit.LimitAction;
import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.limit.LimitWindow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * V31's pins, on the REAL migration file against real Postgres (the restated-formula lesson: the
 * file is read from the classpath and executed, never re-typed). The old limit columns become
 * rules; nothing reads them; the columns still decide everything.
 *
 * <p>The hazard pinned hardest: AN ABSENT LIMIT PRODUCES NO RULE, NOT A ZERO-BUDGET WALL - both
 * absence spellings (null and zero), at every level. And belt beside braces: every projected row
 * is loaded THROUGH THE DOMAIN CONSTRUCTOR, which independently refuses a non-positive budget -
 * a projected wall cannot even be represented.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class LimitProjectionTest {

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

    @Autowired DataSource dataSource;
    @Autowired LimitRuleRepository repo;

    private JdbcTemplate jdbc;

    private final UUID orgA = UUID.randomUUID();     // every column kind set + concurrency
    private final UUID orgNull = UUID.randomUUID();  // all limits NULL - absence, spelling one
    private final UUID orgZero = UUID.randomUUID();  // rpm ZERO - absence, spelling two
    private final UUID appX = UUID.randomUUID();     // tpm only
    private final UUID userU = UUID.randomUUID();    // in orgA: rpm + DAILY budget
    private final UUID userLoose = UUID.randomUUID();// no org, no app: the root fallback
    private final UUID keyK = UUID.randomUUID();     // in appX/orgA, scope_id NULL: the V26 recompute

    @BeforeEach
    void seed() {
        jdbc = new JdbcTemplate(dataSource);
        repo.deleteAll();
        jdbc.update("INSERT INTO organizations (id, name, rpm_limit, tpm_limit, max_budget, budget_window, concurrency_limit) "
                + "VALUES (?, 'proj-a', 100, 50000, 300.5, 'WEEKLY', 7)", orgA);
        jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'proj-null')", orgNull);
        jdbc.update("INSERT INTO organizations (id, name, rpm_limit) VALUES (?, 'proj-zero', 0)", orgZero);
        jdbc.update("INSERT INTO apps (id, org_id, name, tpm_limit) VALUES (?, ?, 'proj-x', 1000)", appX, orgA);
        jdbc.update("INSERT INTO users (id, org_id, email, rpm_limit, max_budget, budget_window) "
                + "VALUES (?, ?, 'u@t.io', 10, 25, 'DAILY')", userU, orgA);
        jdbc.update("INSERT INTO users (id, email, tpm_limit) VALUES (?, 'loose@t.io', 5)", userLoose);
        jdbc.update("INSERT INTO api_keys (id, key_hash, org_id, app_id, rpm_limit, max_budget, scope_id) "
                + "VALUES (?, 'hash-' || ?::text, ?, ?, 5, 10, NULL)", keyK, keyK, orgA, appX);
        project();
    }

    private void project() {
        try {
            jdbc.execute(new String(new org.springframework.core.io.ClassPathResource(
                    "db/migration/V31__project_limits_into_rules.sql").getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<LimitRule> rulesAt(UUID scopeId, LimitAmount amount) {
        return repo.findAll().stream().map(LimitRuleEntity::toDomain)
                .filter(r -> r.scopeId().equals(scopeId) && r.amount() == amount)
                .toList();
    }

    @Test
    @DisplayName("each column kind projects the rule it should: right scope, amount, window")
    void eachColumnKindProjectsItsRule() {
        UUID orgScope = Derivation.orgScopeId(orgA);

        LimitRule rpm = rulesAt(orgScope, LimitAmount.REQUESTS).get(0);
        assertThat(rpm.budget()).isEqualTo(new BigDecimal("100.000000"));
        assertThat(rpm.window()).isEqualTo(
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null));
        assertThat(rpm.appliesWhen()).as("an org rule applies to all traffic").isEmpty();
        assertThat(rpm.countBy()).as("one shared counter").isEmpty();
        assertThat(rpm.action()).isEqualTo(LimitAction.BLOCK);
        assertThat(rpm.actionAppliesTo()).isEqualTo(LimitAttribute.SCOPE);

        LimitRule tpm = rulesAt(orgScope, LimitAmount.TOKENS).get(0);
        assertThat(tpm.budget()).isEqualTo(new BigDecimal("50000.000000"));

        LimitRule budget = rulesAt(orgScope, LimitAmount.COST).get(0);
        assertThat(budget.budget()).isEqualTo(new BigDecimal("300.500000"));
        assertThat(budget.window()).as("WEEKLY -> calendar week anchored Monday 00:00 UTC "
                        + "(BudgetReset's own documented semantics)")
                .isEqualTo(new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.WEEK,
                        new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, 1)));

        assertThat(rulesAt(Derivation.appScopeId(appX), LimitAmount.TOKENS))
                .as("the app's tpm attaches at the app's GROUP scope").hasSize(1);
    }

    @Test
    @DisplayName("an absent limit produces NO rule - both spellings, and the domain refuses the wall anyway")
    void absentLimitsProjectNothing() {
        assertThat(repo.findAll().stream().map(LimitRuleEntity::toDomain)
                .filter(r -> r.scopeId().equals(Derivation.orgScopeId(orgNull))
                        || r.scopeId().equals(Derivation.orgScopeId(orgZero))))
                .as("null limits and ZERO limits both mean 'no limit at this level' - a "
                        + "zero-budget rule would be a wall, found by a customer")
                .isEmpty();

        assertThat(repo.count()).as("exactly the nine set limits project, nothing else: "
                + "orgA 3, appX 1, userU 2, userLoose 1, keyK 2 - and concurrency NEVER "
                + "(a gauge, not a counter)").isEqualTo(9);

        assertThatCode(() -> repo.findAll().forEach(LimitRuleEntity::toDomain))
                .as("every projected row is a VALID rule - the constructor would refuse a "
                        + "zero budget, so a projected wall cannot even load")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a user's rule governs the principal at their org; a key's governs the credential at its own scope")
    void userAndKeyRulesGovernTheRightSubject() {
        LimitRule userRule = rulesAt(Derivation.orgScopeId(orgA), LimitAmount.REQUESTS).stream()
                .filter(r -> !r.appliesWhen().isEmpty()).findFirst().orElseThrow();
        assertThat(userRule.appliesWhen())
                .as("pinned to the person").isEqualTo(Map.of(LimitAttribute.PRINCIPAL, userU.toString()));
        assertThat(userRule.countBy())
                .as("one counter for that person wherever their keys are - what user=<id> does today")
                .containsExactly(LimitAttribute.PRINCIPAL);
        assertThat(userRule.actionAppliesTo()).isEqualTo(LimitAttribute.PRINCIPAL);

        LimitRule userBudget = rulesAt(Derivation.orgScopeId(orgA), LimitAmount.COST).stream()
                .filter(r -> !r.appliesWhen().isEmpty()).findFirst().orElseThrow();
        assertThat(userBudget.window().unit()).as("DAILY budget_window").isEqualTo(LimitWindow.Unit.DAY);
        assertThat(userBudget.window().anchor().dayOfPeriod()).as("a daily window needs no day").isNull();

        LimitRule loose = rulesAt(Derivation.rootScopeId(), LimitAmount.TOKENS).get(0);
        assertThat(loose.appliesWhen())
                .as("a user with no org and no app attaches at the ROOT - the credentialScopeId "
                        + "precedent: a shorter path composes correctly")
                .isEqualTo(Map.of(LimitAttribute.PRINCIPAL, userLoose.toString()));

        List<LimitRule> keyRules = rulesAt(Derivation.appScopeId(appX), LimitAmount.REQUESTS);
        assertThat(keyRules).as("the key's scope_id was NULL - the V26 expression recomputes to "
                + "the app scope").hasSize(1);
        assertThat(keyRules.get(0).appliesWhen())
                .isEqualTo(Map.of(LimitAttribute.CREDENTIAL, keyK.toString()));
        assertThat(keyRules.get(0).countBy()).containsExactly(LimitAttribute.CREDENTIAL);
        LimitRule keyBudget = rulesAt(Derivation.appScopeId(appX), LimitAmount.COST).get(0);
        assertThat(keyBudget.window().unit())
                .as("api_keys carry no budget_window - the documented MONTHLY default")
                .isEqualTo(LimitWindow.Unit.MONTH);
    }

    @Test
    @DisplayName("the projection is idempotent: running it again changes nothing")
    void projectionIsIdempotent() {
        long before = repo.count();
        List<UUID> idsBefore = repo.findAll().stream().map(e -> e.toDomain().id()).sorted().toList();

        project();

        assertThat(repo.count()).isEqualTo(before);
        assertThat(repo.findAll().stream().map(e -> e.toDomain().id()).sorted().toList())
                .as("same deterministic ids, nothing re-inserted, nothing mutated")
                .isEqualTo(idsBefore);
    }
}
