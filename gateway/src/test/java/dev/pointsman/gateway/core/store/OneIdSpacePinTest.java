package dev.pointsman.gateway.core.store;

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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE ONE-ID-SPACE PIN, specified in docs/project/design/platform/identity-ruling.md and built here because
 * Arc B is the first slice that writes a principal id into a rules-shaped structure.
 *
 * <p>The assertion: every distinct id under {@code applies_when.principal} in
 * {@code limit_rules} is a row in {@code principals}; every id under
 * {@code applies_when.credential} is a row in {@code api_keys}; and (the Arc B extension)
 * every {@code policy_value.subject_id} under kind PRINCIPAL or CREDENTIAL has the same home.
 *
 * <p>Why a test and not a constraint: grants enforce their half by foreign key; a JSON
 * attribute and a one-column-two-referents subject id structurally cannot, which is exactly
 * how a third writer would re-split the id space with nothing catching it until a query
 * silently returned nothing. The write doors validate what they can; this pin is the
 * estate-level walk that catches writers the doors never saw.
 *
 * <p>On REAL POSTGRES: the walk is SQL over the migration-built schema, because that is the
 * shape production has, and because a walker that only works against H2's entity-built twin
 * would prove nothing about the tables the ruling names.
 *
 * <p><b>The walker detects, the test proves it both ways:</b> a clean world walks clean, and
 * a planted violation in EACH of the four id channels (rule principal, rule credential,
 * policy principal, policy credential) is found - planted with raw SQL, exactly as a
 * door-bypassing writer would.
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class OneIdSpacePinTest {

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
    @Autowired CoreStore core;

    /**
     * The walk itself. Four queries, one per id channel; each returns the ids that have NO
     * home row. The JSON access is Postgres syntax on purpose (see the class javadoc).
     */
    private List<String> homeless() {
        String[] queries = {
                // limit_rules applies_when.principal -> principals
                "select 'rule principal ' || (applies_when::jsonb ->> 'principal') from limit_rules"
                        + " where applies_when::jsonb ? 'principal'"
                        + " and not exists (select 1 from principals p"
                        + "   where p.id = (applies_when::jsonb ->> 'principal')::uuid)",
                // limit_rules applies_when.credential -> api_keys
                "select 'rule credential ' || (applies_when::jsonb ->> 'credential') from limit_rules"
                        + " where applies_when::jsonb ? 'credential'"
                        + " and not exists (select 1 from api_keys k"
                        + "   where k.id = (applies_when::jsonb ->> 'credential')::uuid)",
                // policy_value PRINCIPAL subject -> principals
                "select 'policy principal ' || subject_id from policy_value"
                        + " where subject_kind = 'PRINCIPAL'"
                        + " and not exists (select 1 from principals p where p.id = subject_id)",
                // policy_value CREDENTIAL subject -> api_keys
                "select 'policy credential ' || subject_id from policy_value"
                        + " where subject_kind = 'CREDENTIAL'"
                        + " and not exists (select 1 from api_keys k where k.id = subject_id)",
        };
        return java.util.Arrays.stream(queries)
                .flatMap(q -> jdbc.queryForList(q, String.class).stream())
                .toList();
    }

    @BeforeEach
    void clean() {
        jdbc.update("delete from policy_value");
        jdbc.update("delete from limit_rules");
        jdbc.update("delete from grants");
        jdbc.update("delete from api_keys");
        jdbc.update("delete from principals");
    }

    private UUID seedScope() {
        int n = jdbc.queryForObject("select count(*) from scopes where parent_id is null", Integer.class);
        if (n == 0) {
            return core.createRoot("Platform", "platform", null, java.time.Instant.now()).id();
        }
        return jdbc.queryForObject("select id from scopes where parent_id is null limit 1", UUID.class);
    }

    @Test
    @DisplayName("a world written through the doors walks clean")
    void aCleanWorldWalksClean() {
        UUID scope = seedScope();
        var principal = core.createPrincipal(
                dev.pointsman.gateway.core.principal.PrincipalRef.Kind.HUMAN, null, "Raj", null,
                java.time.Instant.now());
        UUID keyId = UUID.randomUUID();
        jdbc.update("insert into api_keys (id, key_hash, kind, allow_policy, status, created_at) "
                + "values (?, ?, 'UNCLASSIFIED', 'INHERIT', 'ACTIVE', now())",
                keyId, "pin-hash-" + keyId);

        jdbc.update("insert into limit_rules (id, scope_id, applies_when, count_by, amount, "
                + "budget, window_kind, window_count, window_unit, anchor_zone, "
                + "anchor_reset_time, anchor_day, action, action_applies_to) values "
                + "(?, ?, ?, '[]', 'COST', 10, 'CALENDAR', 1, 'MONTH', 'UTC', '00:00', 1, "
                + "'BLOCK', 'SCOPE')",
                UUID.randomUUID(), scope, "{\"principal\":\"" + principal.id() + "\"}");
        jdbc.update("insert into policy_value (id, scope_id, subject_kind, subject_id, key, "
                + "value, created_at) values (?, ?, 'CREDENTIAL', ?, 'allowed_models', "
                + "'[\"gpt-4o\"]', now())", UUID.randomUUID(), scope, keyId);

        assertThat(homeless()).isEmpty();
    }

    @Test
    @DisplayName("a planted violation in each of the four id channels is found and named")
    void aPlantedViolationInEveryChannelIsFound() {
        UUID scope = seedScope();
        UUID orphan1 = UUID.randomUUID();
        UUID orphan2 = UUID.randomUUID();
        UUID orphan3 = UUID.randomUUID();
        UUID orphan4 = UUID.randomUUID();

        // planted with raw SQL, exactly as a door-bypassing writer would
        jdbc.update("insert into limit_rules (id, scope_id, applies_when, count_by, amount, "
                + "budget, window_kind, window_count, window_unit, anchor_zone, "
                + "anchor_reset_time, anchor_day, action, action_applies_to) values "
                + "(?, ?, ?, '[]', 'COST', 10, 'CALENDAR', 1, 'MONTH', 'UTC', '00:00', 1, "
                + "'BLOCK', 'SCOPE')",
                UUID.randomUUID(), scope, "{\"principal\":\"" + orphan1 + "\"}");
        jdbc.update("insert into limit_rules (id, scope_id, applies_when, count_by, amount, "
                + "budget, window_kind, window_count, window_unit, anchor_zone, "
                + "anchor_reset_time, anchor_day, action, action_applies_to) values "
                + "(?, ?, ?, '[]', 'COST', 10, 'CALENDAR', 1, 'MONTH', 'UTC', '00:00', 1, "
                + "'BLOCK', 'SCOPE')",
                UUID.randomUUID(), scope, "{\"credential\":\"" + orphan2 + "\"}");
        jdbc.update("insert into policy_value (id, scope_id, subject_kind, subject_id, key, "
                + "value, created_at) values (?, ?, 'PRINCIPAL', ?, 'allowed_models', "
                + "'[\"gpt-4o\"]', now())", UUID.randomUUID(), scope, orphan3);
        jdbc.update("insert into policy_value (id, scope_id, subject_kind, subject_id, key, "
                + "value, created_at) values (?, ?, 'CREDENTIAL', ?, 'allowed_models', "
                + "'[\"gpt-4o\"]', now())", UUID.randomUUID(), scope, orphan4);

        List<String> found = homeless();
        assertThat(found).hasSize(4);
        assertThat(found).anySatisfy(s -> assertThat(s).contains("rule principal").contains(orphan1.toString()));
        assertThat(found).anySatisfy(s -> assertThat(s).contains("rule credential").contains(orphan2.toString()));
        assertThat(found).anySatisfy(s -> assertThat(s).contains("policy principal").contains(orphan3.toString()));
        assertThat(found).anySatisfy(s -> assertThat(s).contains("policy credential").contains(orphan4.toString()));
    }
}
