package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.scope.ScopeRef;
import dev.pointsman.gateway.core.store.CoreStore;
import dev.pointsman.gateway.core.store.Derivation;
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
 * The derivation point's pins, post-retirement: a tenant-less credential counts {@code no_path}
 * (the plain counter that steered the arc), a tenant-backed one counts NOTHING (the
 * agree/disagree comparison is retired - both of its sides derived from the same bundle, so it
 * measured only that a derivation agrees with itself), observe RETURNS the derivation it counted
 * (the single-derivation contract), and the DERIVED path matches the STORED one - the last being
 * what keeps derivation and storage from drifting apart, and the only place
 * {@code loadCredentialPath} is used.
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
    @DisplayName("tenant-less counts no_path; tenant-backed counts NOTHING - the comparison is retired")
    void onlyTenantLessResolutionsAreCounted() {
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();
        UUID appId = UUID.randomUUID();

        ScopePathShadow.observe(meters, null, orgA);    // organisation-backed
        ScopePathShadow.observe(meters, appId, orgB);   // application-backed: same tenant, three elements
        ScopePathShadow.observe(meters, null, null);    // standalone: resolves tenant-less

        assertThat(count("no_path")).isEqualTo(1);
        assertThat(totalCount())
                .as("a tenant-backed credential counts nothing: agree/disagree are retired, "
                        + "and nothing else may quietly take their place")
                .isEqualTo(1);

        assertThat(ScopePathShadow.derive(appId, orgB).path().fromTargetToRoot())
                .extracting(ScopeRef::kind)
                .containsExactly(ScopeRef.Kind.GROUP, ScopeRef.Kind.TENANT, ScopeRef.Kind.PLATFORM);
    }

    @Test
    @DisplayName("observe RETURNS the derivation it counted - the single-derivation contract")
    void observeReturnsTheDerivation() {
        UUID orgId = UUID.randomUUID();

        ScopePathShadow.Derived tenantBacked = ScopePathShadow.observe(meters, null, orgId);
        assertThat(tenantBacked.path())
                .as("what the caller walks is the canonical derivation for the credential")
                .isEqualTo(ScopePathShadow.derive(null, orgId).path());

        ScopePathShadow.Derived tenantLess = ScopePathShadow.observe(meters, null, null);
        assertThat(tenantLess.path())
                .as("tenant-less still RETURNS a (root-only) path - counted, not withheld")
                .isEqualTo(ScopePathShadow.derive(null, null).path());
        assertThat(count("no_path")).isEqualTo(1);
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

    /** Every increment under the meter, whatever its outcome tag - the no-new-outcomes guard. */
    private double totalCount() {
        return meters.find(ScopePathShadow.COUNTER).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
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
