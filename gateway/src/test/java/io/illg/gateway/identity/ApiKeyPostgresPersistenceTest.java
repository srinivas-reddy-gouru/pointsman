package io.illg.gateway.identity;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fix-4 fidelity test: {@link ApiKey}'s Postgres-native columns — {@code model_limits} (JSONB) and
 * {@code allowed_models} ({@code text[]}) — must round-trip on a <em>real</em> Postgres, not H2. H2
 * accepts the Hibernate {@code SqlTypes.JSON}/{@code ARRAY} DDL, but its JSON/array semantics differ,
 * so a mapping bug could pass on H2 and break on Postgres. Booting the full entity model on the
 * container also confirms every entity generates valid Postgres DDL ahead of the cutover.
 *
 * <p>Runs under Testcontainers; {@code disabledWithoutDocker} skips it gracefully where Docker is absent.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class ApiKeyPostgresPersistenceTest {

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
        // Same Instant→timestamptz mapping the app uses, so this exercises the production DDL path.
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",
                () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.flyway.enabled", () -> "false");
    }

    @Autowired
    ApiKeyRepository keys;
    @Autowired
    TestEntityManager em;

    @Test
    void roundTripsModelLimitsJsonbAndAllowedModelsArrayOnPostgres() {
        ApiKey key = new ApiKey("sha-fix4", "ab12cd34");
        key.setAllowedModels(List.of("gpt-4o-mini", "claude-haiku-4-5"));
        key.setModelLimits(Map.of(
                "gpt-4o", new ModelLimit(80, 20000),
                "claude-sonnet-4-6", new ModelLimit(40, null)));   // null inner field must survive JSONB
        key.setMaxBudget(new BigDecimal("123.456789"));            // numeric(18,6): 6 decimals preserved
        ApiKey saved = keys.save(key);

        em.flush();
        em.clear();   // detach so the reload genuinely re-reads Postgres, not the persistence context

        ApiKey loaded = keys.findById(saved.getId()).orElseThrow();
        assertThat(loaded.getAllowedModels())
                .containsExactly("gpt-4o-mini", "claude-haiku-4-5");   // text[] order preserved
        assertThat(loaded.getModelLimits()).containsOnlyKeys("gpt-4o", "claude-sonnet-4-6");
        assertThat(loaded.getModelLimits().get("gpt-4o")).isEqualTo(new ModelLimit(80, 20000));
        assertThat(loaded.getModelLimits().get("claude-sonnet-4-6").tpm()).isNull();
        assertThat(loaded.getMaxBudget()).isEqualByComparingTo("123.456789");
    }

    @Test
    void findsByKeyHashAndTreatsAbsentAllowListAsAllModels() {
        ApiKey key = new ApiKey("sha-nolist", "ffff0000");   // no allowed_models / model_limits set
        keys.save(key);
        em.flush();
        em.clear();

        ApiKey loaded = keys.findByKeyHash("sha-nolist").orElseThrow();
        assertThat(loaded.getAllowedModels()).isNull();
        assertThat(loaded.getAllowPolicy()).isEqualTo(AllowPolicyKind.INHERIT);   // absent list = INHERIT (all)
        assertThat(loaded.getStatus()).isEqualTo(KeyStatus.ACTIVE);
    }
}
