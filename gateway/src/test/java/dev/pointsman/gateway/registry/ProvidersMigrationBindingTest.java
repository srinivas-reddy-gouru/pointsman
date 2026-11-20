package dev.pointsman.gateway.registry;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The checkpoint-1 proof: V7 migrates {@code models.provider_name} (the Phase 1 string) to a
 * {@code models.provider_id} FK <b>without losing a single binding</b> on <b>live registry data</b>.
 * This is the one irreversible-feeling step in Phase 2 — it rewrites existing rows — so it is proven
 * the only honest way: <b>migrate a real Postgres to V6, seed V6-shape model rows carrying
 * {@code provider_name} strings, THEN apply V7 and assert every pre-existing row re-points to the
 * provider row of the same name.</b>
 *
 * <p>Runs Flyway directly (not the Spring context) so the two phases — "the world before V7" and
 * "apply V7" — are explicit. The seeded rows include a provider name that never had a code bean
 * ({@code legacy-vendor}), to prove the defensive backfill preserves even an unrecognised binding.
 */
class ProvidersMigrationBindingTest {

    private static PostgreSQLContainer<?> pg;
    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource ds;

    @BeforeAll
    static void startDb() {
        org.junit.jupiter.api.Assumptions.assumeTrue(dockerAvailable(), "Docker not available — skipping");
        pg = new PostgreSQLContainer<>("postgres:16");
        pg.start();
        ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        ds.setDriverClassName("org.postgresql.Driver");
        jdbc = new JdbcTemplate(ds);
    }

    @AfterAll
    static void stopDb() {
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void v7PreservesEveryPreExistingModelToProviderBinding() {
        // ── Phase 1: the world BEFORE V7 — migrate to V6, then seed V6-shape rows ──
        Flyway.configure().dataSource(ds).target("6").load().migrate();

        // V6 models carry a provider_name STRING. Three bindings: two code providers + one vendor
        // that never had a bean (the row a naive migration would drop or orphan).
        jdbc.update("insert into models (provider_name, model_id, capabilities, enabled) "
                + "values ('openai', 'gpt-legacy', '{}'::jsonb, true)");
        jdbc.update("insert into models (provider_name, model_id, capabilities, enabled) "
                + "values ('anthropic', 'claude-legacy', '{}'::jsonb, true)");
        jdbc.update("insert into models (provider_name, model_id, capabilities, enabled) "
                + "values ('legacy-vendor', 'exotic-legacy', '{}'::jsonb, false)");
        Long before = jdbc.queryForObject("select count(*) from models", Long.class);
        assertThat(before).isEqualTo(3L);

        // ── Phase 2: apply V7 — the migration under test ──
        Flyway.configure().dataSource(ds).target("7").load().migrate();

        // Not one row lost, and every pre-existing binding re-points to the provider of the SAME name.
        assertThat(jdbc.queryForObject("select count(*) from models", Long.class)).isEqualTo(3L);
        List<Map<String, Object>> joined = jdbc.queryForList(
                "select m.model_id, p.name as provider_name, p.adapter_type "
                        + "from models m join providers p on p.id = m.provider_id order by m.model_id");
        assertThat(joined).extracting(r -> r.get("model_id") + "→" + r.get("provider_name"))
                .containsExactly("claude-legacy→anthropic", "exotic-legacy→legacy-vendor", "gpt-legacy→openai");

        // The three code providers backfilled as their named adapter type…
        assertThat(adapterOf("openai")).isEqualTo("openai");
        assertThat(adapterOf("anthropic")).isEqualTo("anthropic");
        assertThat(adapterOf("ollama")).isEqualTo("ollama");
        // …and the unrecognised vendor backfilled as a DISABLED openai_compatible placeholder —
        // binding preserved, operator sees a row to fix rather than a failed migration.
        assertThat(adapterOf("legacy-vendor")).isEqualTo("openai_compatible");
        assertThat(jdbc.queryForObject(
                "select enabled from providers where name = 'legacy-vendor'", Boolean.class)).isFalse();

        // The FK is real and RESTRICT: a provider with a live model is undeletable.
        assertThatThrownBy(() -> jdbc.update("delete from providers where name = 'openai'"))
                .hasMessageContaining("foreign key");

        // UNIQUE(provider_id, model_id) carried over from V6's UNIQUE(provider_name, model_id).
        String openaiId = jdbc.queryForObject(
                "select id::text from providers where name = 'openai'", String.class);
        assertThatThrownBy(() -> jdbc.update("insert into models (provider_id, model_id, capabilities) "
                + "values (?::uuid, 'gpt-legacy', '{}'::jsonb)", openaiId))
                .hasMessageContaining("uq_models_provider_model");

        // provider_name is gone — the name lives solely on providers.name now.
        assertThatThrownBy(() -> jdbc.queryForList("select provider_name from models"))
                .hasMessageContaining("provider_name");
    }

    private String adapterOf(String provider) {
        return jdbc.queryForObject(
                "select adapter_type from providers where name = ?", String.class, provider);
    }

    private static boolean dockerAvailable() {
        try {
            return org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable t) {
            return false;
        }
    }
}
