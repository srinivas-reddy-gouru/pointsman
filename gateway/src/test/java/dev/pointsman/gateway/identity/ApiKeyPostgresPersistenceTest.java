package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.KeyKind;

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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fix-4 fidelity test: {@link ApiKey}'s Postgres-native column — {@code allowed_models}
 * ({@code text[]}) — must round-trip on a <em>real</em> Postgres, not H2. H2 accepts the Hibernate
 * {@code SqlTypes.ARRAY} DDL, but its array semantics differ, so a mapping bug could pass on H2 and
 * break on Postgres. Booting the full entity model on the container also confirms every entity
 * generates valid Postgres DDL ahead of the cutover. (The JSONB {@code model_limits} half of this
 * test went with the column — dead schema, dropped in V21.)
 *
 * <p>Runs under Testcontainers; {@code disabledWithoutDocker} skips it gracefully where Docker is absent.
 */
// SCHEMA: entity-generated on Postgres (create-drop), NOT the migrations. This class proves the
// DIALECT - the text[] column round-trips on a real Postgres and not H2 - and none of the migrations' constraints; FlywayValidateBootTest carries
// those. SchemaProvenanceDeclaredTest requires this line on every create-drop Postgres class so
// "Postgres-backed" cannot be read as "constraints proven" (the 2026-09-04 misreading).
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
    void roundTripsAllowedModelsArrayOnPostgres() {
        ApiKey key = new ApiKey("sha-fix4", "ab12cd34", KeyKind.SERVICE, null);
        key.setAllowedModels(List.of("gpt-4o-mini", "claude-haiku-4-5"));
        ApiKey saved = keys.save(key);

        em.flush();
        em.clear();   // detach so the reload genuinely re-reads Postgres, not the persistence context

        ApiKey loaded = keys.findById(saved.getId()).orElseThrow();
        assertThat(loaded.getAllowedModels())
                .containsExactly("gpt-4o-mini", "claude-haiku-4-5");   // text[] order preserved
        // (max_budget retired with the columns - a key's budget round-trips as a RULE, V30's pin)
    }

    @Test
    void findsByKeyHashAndTreatsAbsentAllowListAsAllModels() {
        ApiKey key = new ApiKey("sha-nolist", "ffff0000", KeyKind.SERVICE, null);   // no allowed_models set
        keys.save(key);
        em.flush();
        em.clear();

        ApiKey loaded = keys.findByKeyHash("sha-nolist").orElseThrow();
        assertThat(loaded.getAllowedModels()).isNull();
        assertThat(loaded.getAllowPolicy()).isEqualTo(AllowPolicyKind.INHERIT);   // absent list = INHERIT (all)
        assertThat(loaded.getStatus()).isEqualTo(KeyStatus.ACTIVE);
    }
}
