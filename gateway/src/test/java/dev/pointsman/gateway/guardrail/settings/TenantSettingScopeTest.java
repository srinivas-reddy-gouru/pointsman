package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.core.store.Derivation;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The scope column's pins on real Postgres (the fast suite is H2 with Flyway disabled and never
 * runs a migration), across their two eras:
 *
 * <p><b>V27</b> made a row's scope EXPRESSIBLE (nullable column, backfilled, "countable gap").
 * <b>V28</b> made it the row's IDENTITY: {@code (scope_id, rule_key)} is the key, NOT NULL is the
 * contract, and the gap era is over - a scopeless row is UNREPRESENTABLE rather than countable.
 * The V27 pins that deliberately inserted scopeless rows retire with the shape they pinned; what
 * replaces them asserts the stronger structural guarantee directly.
 *
 * <p>What must hold now: writes carry the derivation of their organisation (or workspace); one
 * organisation holds its TENANT row and a workspace's GROUP row for the SAME rule side by side
 * (the collision the old {@code (org_id, rule_key)} key forbade - the reason guardrail policy
 * stopped at the organisation); the organisation map holds ONLY tenant rows (a group row must
 * never shadow its org's row in {@code forRule}); and the resolver's two entry points agree.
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

    private UUID orgId;

    @BeforeEach
    void seed() {
        orgId = UUID.randomUUID();
        jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'v28-pin')", orgId);
    }

    @Test
    @DisplayName("V28: a scopeless row is UNREPRESENTABLE - the countable-gap era is over")
    void scopelessRowIsUnrepresentable() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO guardrail_tenant_settings (org_id, rule_key, enabled, mode, params, updated_at, scope_id)
                VALUES (?, 'pii', true, 'enforce', '{}'::jsonb, now(), NULL)
                """, orgId))
                .as("the V27 shape - a row an untaught writer left scopeless - can no longer exist")
                .hasMessageContaining("scope_id");
    }

    @Test
    @DisplayName("a tenant write carries the derivation of its organisation, set at construction")
    void tenantWriteCarriesItsOrgScope() {
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "max-messages", true, "enforce", Map.of()));

        // read the ROW, not the entity - the entity would agree with itself
        assertThat(storedScope(Derivation.orgScopeId(orgId), "max-messages"))
                .as("the stored scope and V26's credential column name the SAME scope for one org")
                .isEqualTo(Derivation.orgScopeId(orgId));
    }

    @Test
    @DisplayName("V28's point: one org holds its TENANT row and a workspace's GROUP row for the SAME rule")
    void tenantAndGroupRowsCoexistForOneRule() {
        UUID appId = UUID.randomUUID();
        jdbc.update("INSERT INTO apps (id, org_id, name) VALUES (?, ?, 'team-a')", appId, orgId);

        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "max-messages", true, "enforce",
                Map.of("max", 50)));
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, appId, "max-messages", true, "enforce",
                Map.of("max", 20)));
        snapshot.reload();

        var path = dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(appId, orgId).path();
        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, path, null))
                .as("the walk composes BOTH rows: tenant 50 then group 20, tighten-only")
                .isEqualTo(20);

        var siblingPath = dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(UUID.randomUUID(), orgId).path();
        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, siblingPath, null))
                .as("a sibling workspace gets the tenant's value - the group row stays the group's")
                .isEqualTo(50);
    }

    @Test
    @DisplayName("the resolver's string lookup is unchanged: the org's OWN row, by organisation")
    void resolverStringLookupUnaffected() {
        assertThat(resolver.effectiveIntParam("max-messages", "max", 100, orgId.toString()))
                .as("an org with no override still gets the global value")
                .isEqualTo(100);

        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "max-messages", true, "enforce",
                Map.of("max", 50)));
        snapshot.reload();

        assertThat(resolver.effectiveIntParam("max-messages", "max", 100, orgId.toString()))
                .as("the row still reaches the resolver through the organisation")
                .isEqualTo(50);
    }

    @Test
    @DisplayName("both maps hold a TENANT row: under its organisation, and under its scope")
    void bothKeysHoldTenantRows() {
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "pii", true, "enforce", Map.of()));
        snapshot.reload();

        var byOrg = snapshot.forRule(orgId.toString(), "pii");
        var byScope = snapshot.forScope(Derivation.orgScopeId(orgId), "pii");

        assertThat(byOrg).as("the organisation key finds it").isNotNull();
        assertThat(byScope).as("the scope key finds the SAME row, not a copy").isEqualTo(byOrg);
    }

    @Test
    @DisplayName("a GROUP row is in the scope map and NOT the organisation map - it must never shadow the org's own row")
    void groupRowIsAbsentFromTheOrgMap() {
        UUID appId = UUID.randomUUID();
        jdbc.update("INSERT INTO apps (id, org_id, name) VALUES (?, ?, 'team-b')", appId, orgId);
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, appId, "pii", true, "enforce", Map.of()));
        snapshot.reload();

        assertThat(snapshot.forScope(Derivation.appScopeId(appId), "pii"))
                .as("the walk finds it at the workspace's scope").isNotNull();
        assertThat(snapshot.forRule(orgId.toString(), "pii"))
                .as("forRule answers 'the org's OWN override' - one team's row applying to the "
                        + "whole organisation would be the shadowing this pin forbids")
                .isNull();
    }

    @Test
    @DisplayName("the two entry points agree: the walked path and the degenerate wrapper resolve the same")
    void bothEntryPointsAgree() {
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, "max-messages", true, "enforce",
                Map.of("max", 50)));
        snapshot.reload();

        var path = dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(null, orgId).path();

        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, path, null))
                .as("the walk finds the row the string lookup finds - same rows, same answer")
                .isEqualTo(resolver.effectiveIntParam("max-messages", "max", 100, orgId.toString()))
                .isEqualTo(50);
    }

    @Test
    @DisplayName("a middle level with no row contributes the identity, it is not a special case")
    void missingMiddleLevelComposesAgainstGlobal() {
        // a GROUP row whose organisation has NO row of its own
        UUID appId = UUID.randomUUID();
        jdbc.update("INSERT INTO apps (id, org_id, name) VALUES (?, ?, 'gap-app')", appId, orgId);
        repo.saveAndFlush(new GuardrailTenantSetting(orgId, appId, "max-messages", true, "enforce",
                Map.of("max", 30)));
        snapshot.reload();

        var path = dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(appId, orgId).path();

        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, path, null))
                .as("the absent tenant level contributes nothing; the group tightens against global")
                .isEqualTo(30);
    }

    /**
     * V29's pin, on the REAL migration file (the restated-formula lesson): retiring rows are
     * copied into the admin audit trail with their contents intact BEFORE deletion - a tenant's
     * restriction is never silently dropped, it is preserved where an operator can move it into
     * the identity allow-set. Re-execution is idempotent (nothing left to copy or delete).
     */
    @Test
    @DisplayName("V29: allowed-models rows are audited with contents, then deleted - loosening is never silent")
    void retiredRuleRowsAreAuditedThenDeleted() throws Exception {
        jdbc.update("""
                INSERT INTO guardrail_settings (rule_key, enabled, mode, params)
                VALUES ('allowed-models', true, 'enforce', '{"models":["gpt-4o"]}'::jsonb)
                """);
        jdbc.update("""
                INSERT INTO guardrail_tenant_settings (org_id, rule_key, enabled, mode, params, updated_at, scope_id)
                VALUES (?, 'allowed-models', true, 'enforce', '{"models":["gpt-4o-mini"]}'::jsonb, now(), ?)
                """, orgId, Derivation.orgScopeId(orgId));

        jdbc.execute(new String(new org.springframework.core.io.ClassPathResource(
                "db/migration/V29__retire_allowed_models_rule.sql").getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8));

        assertThat(jdbc.queryForObject(
                "select count(*) from guardrail_settings where rule_key = 'allowed-models'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from guardrail_tenant_settings where rule_key = 'allowed-models'", Integer.class))
                .isZero();

        List<String> audited = jdbc.queryForList("""
                select detail::text from admin_audit_events
                where action = 'guardrail.rule_retired' and target_id = 'allowed-models'
                """, String.class);
        assertThat(audited).hasSize(2);
        assertThat(String.join("|", audited))
                .as("the restriction's CONTENTS survive, movable into the allow-set")
                .contains("gpt-4o").contains("gpt-4o-mini").contains("identity allow-set");
    }

    @Test
    @DisplayName("a path with no rows at all returns the global value untouched")
    void emptyPathIsGlobal() {
        var path = dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(null, null).path();
        assertThat(resolver.effectiveIntParamAt("max-messages", "max", 100, path, null))
                .isEqualTo(100);
    }

    private UUID storedScope(UUID scope, String rule) {
        return jdbc.queryForObject(
                "select scope_id from guardrail_tenant_settings where scope_id = ? and rule_key = ?",
                UUID.class, scope, rule);
    }
}
