package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.grant.Grant;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.principal.PrincipalRef;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CORE-1b: the store proven against the REAL database - Flyway runs V1..V24 on a Postgres
 * container and Hibernate validate accepts the entities, so the migration and the mapping are
 * proven to agree before anything depends on either. The three app-enforced constraints are
 * asserted by their APPLICATION exception types deliberately: on Postgres the partial indexes
 * would also refuse, but with a different exception - pinning the app-level type is what makes
 * the mutation (removing the app check) visible, and it is what the H2 fast path relies on,
 * since H2 never sees the partial indexes at all.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import(CoreStore.class)
class CoreStoreTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        // the real schema path: Flyway migrates, validate proves the entities match V24
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> "true");
    }

    private static final Instant AT = Instant.parse("2030-01-01T00:00:00Z");

    @Autowired
    CoreStore store;

    @Autowired
    EntityManagerFactory emf;

    @Autowired
    javax.sql.DataSource dataSource;

    org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.junit.jupiter.api.BeforeEach
    void jdbc() {
        jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
    }

    private record Tree(ScopeRef root, ScopeRef apple, ScopeRef health, ScopeRef summarizer) { }

    /** V25 seeds the platform root at migration time, so every PG context now boots into a
     *  world that already has one - the fixture uses it rather than creating a second
     *  (CORE-2a conscious amendment: the projection changed the starting world). */
    private ScopeRef seededRoot() {
        UUID rootId = jdbc.queryForObject("select id from scopes where kind = 'PLATFORM'", UUID.class);
        return store.findScope(rootId).orElseThrow();
    }

    private Tree tree() {
        ScopeRef root = seededRoot();
        ScopeRef apple = store.createScope(root.id(), ScopeRef.Kind.TENANT, "Apple", "apple", null, AT);
        ScopeRef health = store.createScope(apple.id(), ScopeRef.Kind.GROUP, "Health", "health", null, AT);
        ScopeRef summarizer = store.createScope(health.id(), ScopeRef.Kind.GROUP, "Summarizer", "summarizer", null, AT);
        return new Tree(root, apple, health, summarizer);
    }

    @Test
    @DisplayName("a scope tree persists and the path is correct at every depth")
    void treePersistsAndPathCorrectAtEveryDepth() {
        Tree t = tree();
        assertThat(store.loadPath(t.root().id()).orElseThrow().fromTargetToRoot()).hasSize(1);
        ScopePath applePath = store.loadPath(t.apple().id()).orElseThrow();
        assertThat(applePath.fromTargetToRoot()).hasSize(2);
        assertThat(applePath.tenantId()).isEqualTo(t.apple().id());
        ScopePath healthPath = store.loadPath(t.health().id()).orElseThrow();
        assertThat(healthPath.fromTargetToRoot()).hasSize(3);
        assertThat(healthPath.contains(t.apple().id())).isTrue();
        ScopePath deep = store.loadPath(t.summarizer().id()).orElseThrow();
        assertThat(deep.fromTargetToRoot()).hasSize(4);
        assertThat(deep.contains(t.root().id())).isTrue();
        assertThat(deep.tenantId()).isEqualTo(t.apple().id());
        assertThat(store.children(t.apple().id())).extracting(ScopeRef::id)
                .containsExactly(t.health().id());
    }

    @Test
    @DisplayName("ancestor ORDERING is pinned explicitly: target first, root last, ancestors in tree order")
    void loadPathOrderingPinnedTargetFirst() {
        Tree t = tree();
        ScopePath deep = store.loadPath(t.summarizer().id()).orElseThrow();
        // the exact sequence, not just membership - a reversed path that survived construction
        // would produce silently wrong authorization answers
        assertThat(deep.fromTargetToRoot()).extracting(ScopeRef::id).containsExactly(
                t.summarizer().id(), t.health().id(), t.apple().id(), t.root().id());
        assertThat(deep.target().id()).isEqualTo(t.summarizer().id());
        assertThat(deep.root().kind()).isEqualTo(ScopeRef.Kind.PLATFORM);
    }

    @Test
    @DisplayName("the path load is exactly TWO queries: the scope read, then one IN-fetch of every ancestor")
    void loadPathIsExactlyTwoQueries() {
        Tree t = tree();
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        store.loadPath(t.summarizer().id()).orElseThrow();
        assertThat(stats.getPrepareStatementCount())
                .as("one read of the scope + one IN-query for all ancestors - never recursive, "
                        + "never a query per ancestor; this runs on the authorization path")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("sibling slug collision is rejected by the APPLICATION check (the index is the backstop)")
    void siblingSlugCollisionRejected() {
        Tree t = tree();
        assertThatThrownBy(() -> store.createScope(t.apple().id(), ScopeRef.Kind.GROUP,
                "Health 2", "health", null, AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("slug");
    }

    @Test
    @DisplayName("there is exactly one platform root, ever - app wall, index backstop")
    void singlePlatformRootEnforced() {
        // the V25-seeded root is the one that already exists
        assertThatThrownBy(() -> store.createRoot("Another", "platform-2", null, AT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already exists");
    }

    @Test
    @DisplayName("a malformed tree cannot be created: missing parent, TENANT below a group, child PLATFORM")
    void malformedTreeCannotBeCreated() {
        Tree t = tree();
        assertThatThrownBy(() -> store.createScope(UUID.randomUUID(), ScopeRef.Kind.GROUP,
                "Orphan", "orphan", null, AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("parent");
        assertThatThrownBy(() -> store.createScope(t.health().id(), ScopeRef.Kind.TENANT,
                "Nested", "nested", null, AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("directly below");
        assertThatThrownBy(() -> store.createScope(t.apple().id(), ScopeRef.Kind.PLATFORM,
                "Root 2", "root-2", null, AT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("alive grant lookup excludes expired and revoked, at the injected instant")
    void aliveGrantLookupExcludesExpiredAndRevoked() {
        Tree t = tree();
        PrincipalRef raj = store.createPrincipal(PrincipalRef.Kind.HUMAN, t.apple().id(),
                "Raj", "raj@apple.example", AT);
        store.createGrant(raj.id(), t.health().id(), Role.ADMIN, "DIRECT", null, null, AT);
        store.createGrant(raj.id(), t.apple().id(), Role.VIEWER, "DIRECT", AT.minusSeconds(60), null,
                AT.minusSeconds(3600));                                        // already expired at AT
        UUID revoked = store.createGrant(raj.id(), t.summarizer().id(), Role.DEVELOPER, "DIRECT",
                null, null, AT);
        store.revokeGrant(revoked, AT);

        List<Grant> alive = store.aliveGrantsFor(raj.id(), AT);
        assertThat(alive).extracting(Grant::scopeId).containsExactly(t.health().id());
        // and the expiry boundary respects the injected instant, not any clock
        assertThat(store.aliveGrantsFor(raj.id(), AT.minusSeconds(120)))
                .as("before the expiry, the expiring grant is alive")
                .extracting(Grant::scopeId)
                .contains(t.apple().id());
    }

    @Test
    @DisplayName("one alive grant per principal per scope; revoke-then-grant is the role-change path")
    void oneAliveGrantPerPrincipalScope() {
        Tree t = tree();
        PrincipalRef priya = store.createPrincipal(PrincipalRef.Kind.HUMAN, t.apple().id(),
                "Priya", "priya@apple.example", AT);
        UUID first = store.createGrant(priya.id(), t.health().id(), Role.DEVELOPER, "DIRECT", null, null, AT);
        assertThatThrownBy(() -> store.createGrant(priya.id(), t.health().id(), Role.ADMIN,
                "DIRECT", null, null, AT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("alive grant already exists");
        store.revokeGrant(first, AT);
        store.createGrant(priya.id(), t.health().id(), Role.ADMIN, "DIRECT", null, null, AT);
        assertThat(store.aliveGrantsFor(priya.id(), AT)).extracting(Grant::role)
                .containsExactly(Role.ADMIN);
    }

    @Test
    @DisplayName("email uniqueness holds for platform staff too - the case the partial index cannot cover")
    void platformStaffEmailUniqueness() {
        store.createPrincipal(PrincipalRef.Kind.HUMAN, null, "Op One", "ops@platform.example", AT);
        assertThatThrownBy(() -> store.createPrincipal(PrincipalRef.Kind.HUMAN, null,
                "Op Two", "ops@platform.example", AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("platform staff");
    }

    @Test
    @DisplayName("mapping preserves every record component - nothing is silently dropped")
    void mappingPreservesEveryComponent() throws Exception {
        Tree t = tree();
        PrincipalRef p = store.createPrincipal(PrincipalRef.Kind.SERVICE, t.apple().id(),
                "terraform", null, AT);
        store.createGrant(p.id(), t.health().id(), Role.ADMIN, "DIRECT", AT.plusSeconds(3600),
                p.id(), AT);
        Grant grant = store.aliveGrantsFor(p.id(), AT).get(0);
        PrincipalRef principal = store.findPrincipal(p.id()).orElseThrow();
        ScopeRef scope = store.findScope(t.health().id()).orElseThrow();

        // reflective preservation: every component of every mapped record is populated when the
        // source row populates it (the technique that caught the 5-arg rebuild dropping a field)
        for (var pair : List.of(
                new Object[]{grant, Grant.class},
                new Object[]{principal, PrincipalRef.class},
                new Object[]{scope, ScopeRef.class})) {
            Object value = pair[0];
            Class<?> type = (Class<?>) pair[1];
            for (RecordComponent rc : type.getRecordComponents()) {
                assertThat(rc.getAccessor().invoke(value))
                        .as("%s.%s must survive the entity-to-record mapping", type.getSimpleName(), rc.getName())
                        .isNotNull();
            }
        }
    }
}
