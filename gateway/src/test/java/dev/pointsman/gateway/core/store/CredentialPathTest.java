package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.scope.ScopeRef;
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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CoreStore#loadCredentialPath} - the path a credential resolves to, plus the SOURCE
 * identifier each scope on it was derived from. Nothing calls the method yet; these pins are what
 * make it a proven field rather than an unread one.
 *
 * <p>The scopes here are inserted with V25's DERIVED identifiers rather than through
 * {@code createScope}, because the whole point of the map is that a scope's id is
 * {@code md5(seed)} of the old identifier - a randomly-generated scope id would make the match
 * vacuous and the pins would pass while proving nothing.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import(CoreStore.class)
class CredentialPathTest {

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
    @Autowired javax.sql.DataSource dataSource;

    private JdbcTemplate jdbc;
    private UUID rootId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        rootId = jdbc.queryForObject("select id from scopes where kind = 'PLATFORM'", UUID.class);
    }

    @Test
    @DisplayName("a credential under an application: three elements, and the tenant entry is the organisation id")
    void applicationShapedCredential() {
        UUID orgId = UUID.randomUUID();
        UUID appId = UUID.randomUUID();
        UUID orgScope = insertScope(Derivation.orgScopeId(orgId), rootId, "TENANT", 1);
        UUID appScope = insertScope(Derivation.appScopeId(appId), orgScope, "GROUP", 2);

        CoreStore.Sourced sourced = store.loadCredentialPath(appScope, appId, orgId).orElseThrow();

        assertThat(sourced.path().fromTargetToRoot())
                .extracting(ScopeRef::kind)
                .containsExactly(ScopeRef.Kind.GROUP, ScopeRef.Kind.TENANT, ScopeRef.Kind.PLATFORM);
        assertThat(sourced.sources())
                .as("the tenant element resolves back to the ORGANISATION id, not its scope id")
                .containsEntry(orgScope, orgId)
                .containsEntry(appScope, appId)
                .doesNotContainKey(rootId);
    }

    @Test
    @DisplayName("a credential with only an organisation: two elements, tenant entry is the organisation id")
    void organisationShapedCredential() {
        UUID orgId = UUID.randomUUID();
        UUID orgScope = insertScope(Derivation.orgScopeId(orgId), rootId, "TENANT", 1);

        CoreStore.Sourced sourced = store.loadCredentialPath(orgScope, null, orgId).orElseThrow();

        assertThat(sourced.path().fromTargetToRoot())
                .extracting(ScopeRef::kind)
                .containsExactly(ScopeRef.Kind.TENANT, ScopeRef.Kind.PLATFORM);
        assertThat(sourced.sources()).isEqualTo(Map.of(orgScope, orgId));
    }

    @Test
    @DisplayName("a standalone credential: the root alone, and the map is empty")
    void standaloneCredential() {
        CoreStore.Sourced sourced = store.loadCredentialPath(rootId, null, null).orElseThrow();

        assertThat(sourced.path().fromTargetToRoot())
                .extracting(ScopeRef::kind)
                .containsExactly(ScopeRef.Kind.PLATFORM);
        assertThat(sourced.sources())
                .as("the platform root was derived from nothing, so it has no source")
                .isEmpty();
    }

    /** V25's shape: derived id, root-first path column, depth. */
    private UUID insertScope(UUID id, UUID parentId, String kind, int depth) {
        String parentPath = jdbc.queryForObject(
                "select path from scopes where id = ?", String.class, parentId);
        jdbc.update("""
                INSERT INTO scopes (id, parent_id, kind, name, slug, path, depth, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE', now())
                """, id, parentId, kind, "pin-" + kind, "pin-" + id.toString().substring(0, 8),
                parentPath + "/" + id, depth);
        return id;
    }
}
