package io.illg.gateway.core.store;

import io.illg.gateway.core.limit.CalendarAnchor;
import io.illg.gateway.core.limit.LimitAction;
import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.limit.LimitWindow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V30 and the entity agree, proven the way the scope migration proved it: Flyway ON and Hibernate
 * schema validation against REAL Postgres - booting this context at all is the agreement proof,
 * since the fast suite (H2 from the entity, Flyway off) structurally cannot compare the two. The
 * save/load round-trip then proves the TEXT-JSON structures and NUMERIC(20,6) budget survive a
 * real engine, not just the in-memory mapping.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class LimitRuleStoreTest {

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

    @Autowired LimitRuleRepository repo;
    @Autowired jakarta.persistence.EntityManager em;

    @Test
    @DisplayName("a rule survives real Postgres unchanged - JSON text, NUMERIC(20,6), anchor halves and all")
    void ruleSurvivesPostgresUnchanged() {
        LimitRule rule = new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(LimitAttribute.MODEL, "gpt-4o", LimitAttribute.PROVIDER, "openai"),
                List.of(LimitAttribute.PRINCIPAL),
                LimitAmount.COST, new BigDecimal("300.5"),
                new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
                        new CalendarAnchor(ZoneId.of("Asia/Kolkata"), LocalTime.of(9, 0), 1)),
                LimitAction.BLOCK, LimitAttribute.SCOPE, Duration.ofHours(6));

        repo.saveAndFlush(LimitRuleEntity.fromDomain(rule));

        assertThat(repo.findById(rule.id()).orElseThrow().toDomain())
                .as("what Postgres returns is the rule that was configured, exactly")
                .isEqualTo(rule);
    }

    @Test
    @DisplayName("a request-count budget and a money budget share the column without losing either")
    void oneNumericColumnHoldsBothKindsOfNumber() {
        LimitRule requests = new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("99999999999999"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
        LimitRule cost = new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.COST, new BigDecimal("0.000001"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.DAY, null),
                LimitAction.WARN, LimitAttribute.SCOPE, null);

        repo.saveAndFlush(LimitRuleEntity.fromDomain(requests));
        repo.saveAndFlush(LimitRuleEntity.fromDomain(cost));

        assertThat(repo.findById(requests.id()).orElseThrow().toDomain().budget())
                .as("14 integer digits of request count, intact")
                .isEqualTo(new BigDecimal("99999999999999.000000"));
        assertThat(repo.findById(cost.id()).orElseThrow().toDomain().budget())
                .as("one micro of money, intact")
                .isEqualTo(new BigDecimal("0.000001"));
    }

    @Test
    @DisplayName("a row storing an unimplemented action REFUSES STARTUP, naming it - the boot guard degrades on unreadable, never on unenforceable")
    void unimplementedActionRowRefusesStartup() {
        // such a row cannot arrive through the write path (fromDomain refuses) - hand-insert it,
        // (HALT_SESSION - the one action still behind its ruling)
        // the hand-edited-row case the load-through-the-constructor guard exists for
        em.createNativeQuery("insert into limit_rules (id, scope_id, applies_when, count_by, "
                        + "amount, budget, window_kind, window_count, window_unit, action, "
                        + "action_applies_to) values (:id, :scope, '{}', '[]', 'REQUESTS', 10, "
                        + "'ROLLING', 1, 'MINUTE', 'HALT_SESSION', 'SCOPE')")
                .setParameter("id", UUID.randomUUID())
                .setParameter("scope", UUID.randomUUID())
                .executeUpdate();

        LimitRuleSnapshot snapshot = new LimitRuleSnapshot(repo);
        org.assertj.core.api.Assertions.assertThatThrownBy(snapshot::reload)
                .as("a reload refuses the row by name")
                .isInstanceOf(LimitRuleSnapshot.UnimplementedActionException.class)
                .hasMessageContaining("HALT_SESSION")
                .hasMessageContaining("not yet implemented");
        org.assertj.core.api.Assertions.assertThatThrownBy(snapshot::initialLoad)
                .as("STARTUP refuses too - the mutation that lets boot treat it as BLOCK must "
                        + "redden this")
                .isInstanceOf(LimitRuleSnapshot.UnimplementedActionException.class)
                .hasMessageContaining("HALT_SESSION");
    }
}
