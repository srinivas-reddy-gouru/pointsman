package io.illg.gateway.guardrail.settings;

import io.illg.gateway.core.store.Derivation;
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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V27's pins, on real Postgres because the fast suite is H2 with Flyway disabled and never runs
 * the migration at all.
 *
 * <p>The column exists so a GROUP-scoped settings row becomes EXPRESSIBLE. Nothing creates one and
 * nothing reads the column - the resolver still looks rows up by {@code org_id} - so what has to
 * be proven is that the backfill and the write path agree with each other and with V26's
 * derivation, and that the resolver's answers did not move.
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class TenantSettingScopeTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired GuardrailTenantSettingRepository repo;
    @Autowired GuardrailResolver resolver;
    @Autowired GuardrailTenantSettings snapshot;

    /**
     * V27 ITSELF, read from the classpath and re-executed - NOT a copy of its expression.
     *
     * <p>A restated formula is the exact hole this project has been burned by: a test that
     * re-types the SQL passes with the migration's seed changed, because both sides never meet.
     * The first version of this test did that and a mutation survived. Executing the real file is
     * what makes the mutation bite.
     */
    private String migrationSql() throws Exception {
        return new String(new org.springframework.core.io.ClassPathResource(
                "db/migration/V27__guardrail_tenant_scope.sql").getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
    }

    private UUID orgId;

    @BeforeEach
    void seed() {
        orgId = UUID.randomUUID();
        jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'v27-pin')", orgId);
    }

    @Test
    @DisplayName("a row that existed before the column gets the derivation of its organisation id")
    void backfillMatchesDerivation() throws Exception {
        // the pre-V27 shape: a row with no scope, exactly as it would have existed
        jdbc.update("""
                INSERT INTO guardrail_tenant_settings (org_id, rule_key, enabled, mode, params, updated_at, scope_id)
                VALUES (?, 'pii', true, 'enforce', '{}'::jsonb, now(), NULL)
                """, orgId);

        jdbc.execute(migrationSql());

        assertThat(storedScope(orgId, "pii"))
                .as("the backfill and V26's credential column name the SAME scope for one org")
                .isEqualTo(Derivation.orgScopeId(orgId));
    }

    @Test
    @DisplayName("a row written at runtime gets one too, via @PrePersist on the entity")
    void runtimeWriteGetsAScope() throws Exception {
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "max-messages", true, "enforce", Map.of()));

        // read the ROW, not the entity - the entity would agree with itself
        assertThat(storedScope(orgId, "max-messages"))
                .as("every writer of this table passes through @PrePersist")
                .isEqualTo(Derivation.orgScopeId(orgId));

        // and the backfill leaves it alone, because it is already set
        jdbc.execute(migrationSql());
        assertThat(storedScope(orgId, "max-messages")).isEqualTo(Derivation.orgScopeId(orgId));
    }

    @Test
    @DisplayName("no row is left without a scope after the migration")
    void everyRowHasAScope() throws Exception {
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "pii", true, "enforce", Map.of()));
        jdbc.execute(migrationSql());

        Integer missing = jdbc.queryForObject(
                "select count(*) from guardrail_tenant_settings where scope_id is null", Integer.class);
        assertThat(missing).isZero();
    }

    @Test
    @DisplayName("the resolver is unchanged - the claim that makes this safe")
    void resolverUnaffected() {
        // no row: the resolver returns the global value untouched
        assertThat(resolver.effectiveIntParam("max-messages", "max", 100, orgId.toString()))
                .as("an org with no override still gets the global value")
                .isEqualTo(100);

        // a real tightening row, reached the way it always was - by ORGANISATION, not by scope
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "max-messages", true, "enforce",
                Map.of("max", 50)));
        snapshot.reload();

        assertThat(resolver.effectiveIntParam("max-messages", "max", 100, orgId.toString()))
                .as("the row still reaches the resolver through org_id, scope column or not")
                .isEqualTo(50);
    }

    @Test
    @DisplayName("both maps hold the SAME rows: present under its organisation, present under its scope")
    void bothKeysHoldTheSameRows() {
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "pii", true, "enforce", Map.of()));
        snapshot.reload();

        var byOrg = snapshot.forRule(orgId.toString(), "pii");
        var byScope = snapshot.forScope(Derivation.orgScopeId(orgId), "pii");

        assertThat(byOrg).as("the organisation key still finds it").isNotNull();
        assertThat(byScope).as("the scope key finds the SAME row, not a copy").isEqualTo(byOrg);
    }

    @Test
    @DisplayName("a row with NO scope is in the organisation map and NOT the scope map - the gap stays countable")
    void nullScopeRowIsAbsentFromTheScopeMap() {
        // the pre-V27 shape, written straight to the table so @PrePersist cannot fill it in
        jdbc.update("""
                INSERT INTO guardrail_tenant_settings (org_id, rule_key, enabled, mode, params, updated_at, scope_id)
                VALUES (?, 'pii', true, 'enforce', '{}'::jsonb, now(), NULL)
                """, orgId);
        snapshot.reload();

        assertThat(snapshot.forRule(orgId.toString(), "pii"))
                .as("the organisation map carries it as it always did").isNotNull();
        assertThat(snapshot.forScope(Derivation.orgScopeId(orgId), "pii"))
                .as("inventing a scope key here would erase the thing being measured").isNull();
    }

    @Test
    @DisplayName("the two entry points agree: the walked path and the degenerate wrapper resolve the same")
    void bothEntryPointsAgree() {
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "max-messages", true, "enforce",
                Map.of("max", 50)));
        snapshot.reload();

        var path = io.illg.gateway.core.shadow.ScopePathShadow.derive(null, orgId).path();

        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, path, null))
                .as("the walk finds the row the string lookup finds - same rows, same answer")
                .isEqualTo(resolver.effectiveIntParam("max-messages", "max", 100, orgId.toString()))
                .isEqualTo(50);
    }

    @Test
    @DisplayName("a middle level with no row contributes the identity, it is not a special case")
    void missingMiddleLevelComposesAgainstGlobal() {
        // a GROUP row with NO organisation row above it
        UUID appId = UUID.randomUUID();
        jdbc.update("INSERT INTO apps (id, org_id, name) VALUES (?, ?, 'gap-app')", appId, orgId);
        jdbc.update("""
                INSERT INTO guardrail_tenant_settings (org_id, rule_key, enabled, mode, params, updated_at, scope_id)
                VALUES (?, 'max-messages', true, 'enforce', '{"max": 30}'::jsonb, now(), ?)
                """, UUID.randomUUID(), Derivation.appScopeId(appId));
        snapshot.reload();

        var path = io.illg.gateway.core.shadow.ScopePathShadow.derive(appId, orgId).path();

        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, path, null))
                .as("the absent tenant level contributes nothing; the group tightens against global")
                .isEqualTo(30);
    }

    @Test
    @DisplayName("a path with no rows at all returns the global value untouched")
    void emptyPathIsGlobal() {
        var path = io.illg.gateway.core.shadow.ScopePathShadow.derive(null, null).path();
        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, path, null))
                .isEqualTo(100);
    }

    private UUID storedScope(UUID org, String rule) {
        return jdbc.queryForObject(
                "select scope_id from guardrail_tenant_settings where org_id = ? and rule_key = ?",
                UUID.class, org, rule);
    }
}
