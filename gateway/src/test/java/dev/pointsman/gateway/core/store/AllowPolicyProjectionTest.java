package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.policy.PolicyKey;
import dev.pointsman.gateway.core.policy.PolicySubject;
import dev.pointsman.gateway.core.policy.PolicyValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V39's cross-engine pin (Arc D step 1) - the FOURTH twin-source derivation in this project,
 * held to the discipline that caught the previous three: every assertion reads the VALUE IN
 * THE ROW the SQL wrote and compares it against what the JAVA writer produces for the same
 * input - never against a restatement of either expression. A test that retypes the formula
 * passes with the seed drifted on both sides.
 *
 * <p>What is pinned, by name:
 * <ul>
 *   <li>M-V39-IDS-AGREE: the row ids the migration writes equal
 *       {@code Derivation.allowPolicyScopeRowId}/{@code allowPolicyCredentialRowId} - so a row
 *       written by the dual-write hook (step 2) and one written by this file for the same
 *       column are THE SAME ROW.</li>
 *   <li>M-V39-SPELLING-AGREES: the value string the SQL writes is byte-identical to the value
 *       string the Java writer ({@code CoreStore.createPolicyValue}) stores for the same set -
 *       one set, one spelling, whichever engine wrote it.</li>
 *   <li>The honest interim, pinned: a USER row with an EXPLICIT list projects NOTHING - the
 *       user level stays row-read until the users projection lands.</li>
 *   <li>INHERIT projects nothing; re-running the file changes nothing (idempotence); every
 *       projected row loads through the domain's closed vocabularies.</li>
 * </ul>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import(CoreStore.class)
class AllowPolicyProjectionTest {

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

    @Autowired CoreStore store;
    @Autowired DataSource dataSource;
    @Autowired org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager em;

    JdbcTemplate jdbc;
    UUID orgId;
    UUID inheritOrgId;
    UUID appId;
    UUID userId;
    UUID keyId;
    UUID backfilledKeyId;

    @BeforeEach
    void oldWorldFixture() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("delete from policy_value");
        orgId = UUID.randomUUID();
        inheritOrgId = UUID.randomUUID();
        appId = UUID.randomUUID();
        userId = UUID.randomUUID();
        keyId = UUID.randomUUID();
        backfilledKeyId = UUID.randomUUID();

        jdbc.update("insert into organizations (id, name, status, allow_policy, allowed_models) "
                + "values (?, 'Apple', 'ACTIVE', 'EXPLICIT', '{m-b,m-a}'::text[])", orgId);
        jdbc.update("insert into organizations (id, name, status, allow_policy) "
                + "values (?, 'Banana', 'ACTIVE', 'INHERIT')", inheritOrgId);
        jdbc.update("insert into apps (id, org_id, name, status, allow_policy, allowed_models) "
                + "values (?, ?, 'Health', 'ACTIVE', 'EXPLICIT', '{m-a}'::text[])", appId, orgId);
        // The honest interim's pin subject: an EXPLICIT user list that must NOT project.
        jdbc.update("insert into users (id, org_id, app_id, email, allow_policy, allowed_models) "
                + "values (?, ?, ?, 'raj@t.io', 'EXPLICIT', '{m-a}'::text[])", userId, orgId, appId);
        // One key WITHOUT scope_id (exercises the COALESCE derivation) and one with it.
        jdbc.update("insert into api_keys (id, key_hash, kind, app_id, org_id, allow_policy, allowed_models) "
                + "values (?, ?, 'UNCLASSIFIED', ?, ?, 'EXPLICIT', '{m-b,m-a}'::text[])",
                keyId, "h-" + keyId, appId, orgId);
        jdbc.update("insert into api_keys (id, key_hash, kind, org_id, scope_id, allow_policy, allowed_models) "
                + "values (?, ?, 'UNCLASSIFIED', ?, ?, 'EXPLICIT', '{m-a}'::text[])",
                backfilledKeyId, "h-" + backfilledKeyId, orgId, Derivation.orgScopeId(orgId));
        // The scopes the FK requires: project the org/app the way V25 and the listener do.
        seedScope(Derivation.rootScopeId(), null, "PLATFORM", "platform");
        seedScope(Derivation.orgScopeId(orgId), Derivation.rootScopeId(), "TENANT", "apple");
        seedScope(Derivation.appScopeId(appId), Derivation.orgScopeId(orgId), "GROUP", "health");
    }

    private void seedScope(UUID id, UUID parentId, String kind, String slug) {
        String path = parentId == null ? id.toString()
                : jdbc.queryForObject("select path from scopes where id = ?", String.class, parentId)
                        + "/" + id;
        int depth = parentId == null ? 0
                : jdbc.queryForObject("select depth from scopes where id = ?", Integer.class, parentId) + 1;
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth) "
                + "values (?, ?, ?, ?, ?, ?, ?) on conflict (id) do nothing",
                id, parentId, kind, slug, slug, path, depth);
    }

    private void runProjection() {
        try {
            String sql = new String(new ClassPathResource(
                    "db/migration/V39__project_allow_lists_into_policy.sql")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            jdbc.execute(sql);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read V39", e);
        }
    }

    @Test
    @DisplayName("org and app become SCOPE rows, keys become CREDENTIAL rows, ids and spelling cross-engine")
    void projectsTheThreeLevels() {
        runProjection();

        // M-V39-IDS-AGREE: the SQL's ids are the Derivation's ids.
        UUID orgScope = Derivation.orgScopeId(orgId);
        UUID appScope = Derivation.appScopeId(appId);
        CoreStore.PolicyRow orgRow = store.findPolicyValue(
                Derivation.allowPolicyScopeRowId(orgScope)).orElseThrow();
        CoreStore.PolicyRow appRow = store.findPolicyValue(
                Derivation.allowPolicyScopeRowId(appScope)).orElseThrow();
        CoreStore.PolicyRow keyRow = store.findPolicyValue(
                Derivation.allowPolicyCredentialRowId(keyId)).orElseThrow();
        CoreStore.PolicyRow backfilledRow = store.findPolicyValue(
                Derivation.allowPolicyCredentialRowId(backfilledKeyId)).orElseThrow();

        // Loaded THROUGH the domain: the closed vocabularies parsed the SQL-written rows.
        assertThat(orgRow.policy().subjectKind()).isEqualTo(PolicySubject.SCOPE);
        assertThat(orgRow.policy().scopeId()).isEqualTo(orgScope);
        assertThat(orgRow.policy().value()).containsExactlyInAnyOrder("m-a", "m-b");
        assertThat(appRow.policy().scopeId()).isEqualTo(appScope);
        assertThat(keyRow.policy().subjectKind()).isEqualTo(PolicySubject.CREDENTIAL);
        assertThat(keyRow.policy().subjectId()).isEqualTo(keyId);
        assertThat(keyRow.policy().scopeId())
                .as("a scope-less key lands at its DERIVED scope, the CoreProjector fallback")
                .isEqualTo(appScope);
        assertThat(backfilledRow.policy().scopeId())
                .as("a backfilled key lands at its STORED scope").isEqualTo(orgScope);

        // M-V39-SPELLING-AGREES: writer vs writer, never a restated formula. The Java writer
        // stores the same set on a fresh scope; the raw column bytes must match the SQL's.
        UUID probeScope = Derivation.appScopeId(UUID.randomUUID());
        seedScope(probeScope, Derivation.rootScopeId(), "GROUP", "probe");
        store.createPolicyValue(new PolicyValue(UUID.randomUUID(), probeScope,
                PolicySubject.SCOPE, null, PolicyKey.ALLOWED_MODELS, Set.of("m-b", "m-a")),
                null, Instant.now());
        em.flush();
        String sqlSpelling = jdbc.queryForObject(
                "select value from policy_value where id = ?", String.class,
                Derivation.allowPolicyScopeRowId(orgScope));
        String javaSpelling = jdbc.queryForObject(
                "select value from policy_value where scope_id = ?", String.class, probeScope);
        assertThat(sqlSpelling)
                .as("one set, one spelling, whichever engine wrote it")
                .isEqualTo(javaSpelling);
    }

    @Test
    @DisplayName("INHERIT projects nothing; the USER level projects nothing (the honest interim); re-run changes nothing")
    void absencesAndIdempotence() {
        runProjection();

        assertThat(store.policiesAt(Derivation.orgScopeId(inheritOrgId)))
                .as("INHERIT is no opinion - no row").isEmpty();
        Integer userRows = jdbc.queryForObject(
                "select count(*) from policy_value where subject_kind = 'PRINCIPAL'", Integer.class);
        assertThat(userRows)
                .as("the user level stays row-read until the users projection lands - a "
                        + "PRINCIPAL row here would put a users id into the principals id space")
                .isZero();

        Integer before = jdbc.queryForObject("select count(*) from policy_value", Integer.class);
        runProjection();
        Integer after = jdbc.queryForObject("select count(*) from policy_value", Integer.class);
        assertThat(after).as("deterministic ids + ON CONFLICT DO NOTHING").isEqualTo(before);
        assertThat(before).isEqualTo(4);   // org + app + two keys, and nothing else
    }
}
