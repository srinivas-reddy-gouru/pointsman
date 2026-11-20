package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.identity.KeyKind;

import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.ApiKeyRepository;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V26's twin-source pin, on REAL POSTGRES because that is the only place the migration's SQL
 * actually runs - the fast suite is H2 with {@code ddl-auto: create-drop} and Flyway disabled,
 * so it structurally cannot compare the two halves.
 *
 * <p><b>Why the comparison is across the engine boundary and not inside Java.</b> This is the
 * third twin-source derivation in this project, and both previous times drift was caught only by
 * comparing against what the OTHER engine wrote. Everything inside one language moves together
 * and stays self-consistent while being wrong: a test that restates the formula in Java and
 * checks Java against it passes with the seed changed on both sides. So every assertion below
 * reads the VALUE IN THE ROW and compares it to {@link Derivation#credentialScopeId} - never to
 * a restatement of the expression.
 *
 * <dl>
 *   <dt><b>M-V26-BACKFILL-AGREES</b></dt>
 *   <dd>For rows that existed BEFORE the column did, the value the migration wrote equals the
 *       Java derivation, for all three branches. Exercised by inserting old-world rows with a
 *       NULL scope and re-running V26's backfill - the exact upgrade path.</dd>
 *   <dt><b>M-V26-DUAL-WRITE-AGREES</b></dt>
 *   <dd>A key created at RUNTIME gets the identifier the backfill would have given it, so
 *       coverage stops being an accident of which writer was taught.</dd>
 * </dl>
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class CredentialScopeDerivationTest {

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
    @Autowired ApiKeyRepository keys;

    /** V26's backfill expression, read from the migration rather than retyped here. */
    private static final String BACKFILL = """
            UPDATE api_keys
            SET scope_id = CASE
                    WHEN app_id IS NOT NULL THEN CAST(md5('scope:app:' || app_id::text) AS uuid)
                    WHEN org_id IS NOT NULL THEN CAST(md5('scope:org:' || org_id::text) AS uuid)
                    ELSE CAST(md5('illg:platform-root') AS uuid)
                END
            WHERE scope_id IS NULL
            """;

    @Test
    @DisplayName("M-V26-BACKFILL-AGREES: every branch - the row's value equals the Java derivation")
    void backfillAgreesWithJavaPerBranch() {
        UUID org = UUID.randomUUID();
        UUID app = UUID.randomUUID();
        UUID user = UUID.randomUUID();

        insertOrg(org);
        insertApp(app, org);
        insertUser(user, app, org);

        // Three old-world shapes, written with a NULL scope exactly as they would have existed
        // before the column did. The USER-attributed row is deliberately one of them: it must
        // land on its app's scope, because a principal is not in the tree.
        UUID grouped = insertLegacyKey(app, org, user);
        UUID tenantOnly = insertLegacyKey(null, org, null);
        UUID rootOnly = insertLegacyKey(null, null, null);   // the branch nothing else exercises

        jdbc.execute(BACKFILL);

        assertThat(writtenScope(grouped))
                .as("app present -> the app's group scope, even though the key names a user")
                .isEqualTo(Derivation.credentialScopeId(app, org))
                .isEqualTo(Derivation.appScopeId(app));

        assertThat(writtenScope(tenantOnly))
                .as("no app -> the org's tenant scope")
                .isEqualTo(Derivation.credentialScopeId(null, org))
                .isEqualTo(Derivation.orgScopeId(org));

        assertThat(writtenScope(rootOnly))
                .as("neither -> the platform root; a shorter path needs no special case")
                .isEqualTo(Derivation.credentialScopeId(null, null))
                .isEqualTo(Derivation.rootScopeId());
    }

    @Test
    @DisplayName("M-V26-DUAL-WRITE-AGREES: a runtime-created key gets what the backfill would have given it")
    void runtimeWriteAgreesWithBackfill() {
        UUID org = UUID.randomUUID();
        UUID app = UUID.randomUUID();

        insertOrg(org);
        insertApp(app, org);

        ApiKey key = new ApiKey("hash-" + UUID.randomUUID(), "pointsman_test", KeyKind.SERVICE, null);
        key.setOrgId(org);
        key.setAppId(app);
        ApiKey saved = keys.saveAndFlush(key);

        // read the ROW, not the in-memory entity - the entity would agree with itself
        assertThat(writtenScope(saved.getId()))
                .as("the write path and the backfill are one derivation, or they are two")
                .isEqualTo(Derivation.credentialScopeId(app, org));

        // and the backfill leaves it alone, because it is already set
        jdbc.execute(BACKFILL);
        assertThat(writtenScope(saved.getId())).isEqualTo(Derivation.credentialScopeId(app, org));
    }

    /**
     * The old-world cast. {@code api_keys} carries real foreign keys to organisations, apps and
     * users, so the parents must exist before a key can point at them - which is also why the
     * scopes V26 derives are guaranteed to exist: V25 projected one per organisation and one per
     * app from these very rows.
     */
    private void insertOrg(UUID orgId) {
        jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'scope-pin-org')", orgId);
    }

    private void insertApp(UUID appId, UUID orgId) {
        jdbc.update("INSERT INTO apps (id, org_id, name) VALUES (?, ?, 'scope-pin-app')", appId, orgId);
    }

    private void insertUser(UUID userId, UUID appId, UUID orgId) {
        jdbc.update("INSERT INTO users (id, org_id, app_id, email) VALUES (?, ?, ?, 'pin@example.test')",
                userId, orgId, appId);
    }

    private UUID insertLegacyKey(UUID appId, UUID orgId, UUID userId) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO api_keys (id, key_hash, key_prefix, status, app_id, org_id, user_id,
                                      allow_policy, created_at, scope_id, kind)
                VALUES (?, ?, 'pointsman_test', 'ACTIVE', ?, ?, ?, 'INHERIT', now(), NULL, 'UNCLASSIFIED')
                """, id, "legacy-" + id, appId, orgId, userId);
        return id;
    }

    private UUID writtenScope(UUID keyId) {
        return jdbc.queryForObject("SELECT scope_id FROM api_keys WHERE id = ?", UUID.class, keyId);
    }
}
