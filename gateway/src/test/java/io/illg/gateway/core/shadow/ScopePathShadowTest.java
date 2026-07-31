package io.illg.gateway.core.shadow;

import io.illg.gateway.core.scope.ScopeRef;
import io.illg.gateway.core.store.CoreStore;
import io.illg.gateway.core.store.Derivation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The data-plane shadow's pins. The comparison counts and never decides, so what has to be true is
 * that it AGREES for credentials that have a tenant, reports NO PATH for those that do not, and
 * that the DERIVED path matches the STORED one - the last being what keeps derivation and storage
 * from drifting apart, and the only place {@code loadCredentialPath} is used.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import(CoreStore.class)
class ScopePathShadowTest {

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
    private MeterRegistry meters;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        rootId = jdbc.queryForObject("select id from scopes where kind = 'PLATFORM'", UUID.class);
        meters = new SimpleMeterRegistry();
    }

    @Test
    @DisplayName("the three shapes count agree, agree, no_path")
    void threeShapesCount() {
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();
        UUID appId = UUID.randomUUID();

        // organisation-backed: today's string IS the organisation id
        ScopePathShadow.observe(meters, null, orgA, orgA.toString());
        // application-backed: same tenant, three elements on the path
        ScopePathShadow.observe(meters, appId, orgB, orgB.toString());
        // standalone: today's string is a key id / salt, which never matched an override row
        ScopePathShadow.observe(meters, null, null, UUID.randomUUID().toString());

        assertThat(count("agree")).isEqualTo(2);
        assertThat(count("no_path")).isEqualTo(1);
        assertThat(count("disagree")).as("no credential here should disagree").isZero();

        assertThat(ScopePathShadow.derive(appId, orgB).path().fromTargetToRoot())
                .extracting(ScopeRef::kind)
                .containsExactly(ScopeRef.Kind.GROUP, ScopeRef.Kind.TENANT, ScopeRef.Kind.PLATFORM);
    }

    @Test
    @DisplayName("a real difference is COUNTED, not swallowed")
    void disagreementIsCounted() {
        UUID orgId = UUID.randomUUID();
        ScopePathShadow.observe(meters, null, orgId, UUID.randomUUID().toString());

        assertThat(count("disagree")).isEqualTo(1);
        assertThat(count("agree")).isZero();
    }

    @Test
    @DisplayName("DERIVED equals STORED: zero queries must produce what the loader loads")
    void derivedMatchesStored() {
        UUID orgId = UUID.randomUUID();
        UUID appId = UUID.randomUUID();
        UUID orgScope = insertScope(Derivation.orgScopeId(orgId), rootId, "TENANT", 1);
        UUID appScope = insertScope(Derivation.appScopeId(appId), orgScope, "GROUP", 2);

        CoreStore.Sourced stored = store.loadCredentialPath(appScope, appId, orgId).orElseThrow();
        ScopePathShadow.Derived derived = ScopePathShadow.derive(appId, orgId);

        assertThat(derived.path()).as("same walk, same order").isEqualTo(stored.path());
        assertThat(derived.sources()).as("same sources").isEqualTo(stored.sources());
        assertThat(derived.tenantSource()).isEqualTo(orgId);
    }

    private double count(String outcome) {
        var c = meters.find(ScopePathShadow.COUNTER).tag("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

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
