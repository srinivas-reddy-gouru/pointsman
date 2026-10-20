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
 * V68 (PF-AO-1, 20 Oct 2026) on a database that already holds V67-era rows: every model row and every dispatch row is
 * preserved, an existing model accepts exactly its model_id (the empty array), an existing dispatch has no reported
 * identity (NULL, never invented), and the two bounds are enforced by the schema.
 */
class AcceptedResponseModelsMigrationTest {

    private static PostgreSQLContainer<?> pg;
    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource ds;

    @BeforeAll
    static void startDb() {
        org.junit.jupiter.api.Assumptions.assumeTrue(org.testcontainers.DockerClientFactory.instance().isDockerAvailable(),
                "Docker not available - skipping");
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
    void v68PreservesV67RowsAndDefaultsToTheExactCanonicalIdentity() {
        Flyway.configure().dataSource(ds).target("67").load().migrate();
        jdbc.update("insert into models (provider_id, model_id, aliases, input_per_1k, output_per_1k, capabilities, enabled) "
                + "values ((select id from providers where name = 'openai'), 'gpt-pre-v68', array['gpt-pre-v68-latest'], "
                + "1.0, 2.0, '{}'::jsonb, true)");
        jdbc.update("insert into provider_dispatches (dispatch_id, request_id, sequence_no, rung_no, try_no, provider, model,"
                + " streaming, dispatched_at, finished_at, outcome, http_status, prompt_tokens, completion_tokens, cost_usd,"
                + " usage_provenance) values (gen_random_uuid(), gen_random_uuid(), 1, 1, 1, 'openai', 'gpt-pre-v68', false,"
                + " now(), now(), 'OBSERVED', 200, 40, 8, 0.056000, 'OBSERVED')");
        long models = count("models");
        long dispatches = count("provider_dispatches");

        Flyway.configure().dataSource(ds).target("68").load().migrate();

        assertThat(count("models")).as("no model row lost").isEqualTo(models);
        assertThat(count("provider_dispatches")).as("no dispatch row lost").isEqualTo(dispatches);
        Map<String, Object> m = jdbc.queryForMap("select model_id, aliases, input_per_1k, "
                + "cardinality(accepted_response_models) as accepted from models where model_id = 'gpt-pre-v68'");
        assertThat(((Number) m.get("accepted")).intValue()).as("exactly model_id is accepted").isZero();
        assertThat(m.get("input_per_1k").toString()).isEqualTo("1.000000");
        Map<String, Object> d = jdbc.queryForMap("select model, outcome, cost_usd, reported_model from provider_dispatches");
        assertThat(d.get("reported_model")).as("no reported identity is invented for an old send").isNull();
        assertThat(d.get("model")).isEqualTo("gpt-pre-v68");
        assertThat(d.get("cost_usd").toString()).isEqualTo("0.056000");
    }

    @Test
    void theSchemaBoundsTheListAndTheReportedIdentity() {
        Flyway.configure().dataSource(ds).load().migrate();
        String seventeen = String.join(",", java.util.stream.IntStream.rangeClosed(1, 17).mapToObj(i -> "'id-" + i + "'").toList());
        assertThatThrownBy(() -> jdbc.update("insert into models (provider_id, model_id, accepted_response_models, enabled) "
                + "values ((select id from providers where name = 'openai'), 'gpt-bound', array[" + seventeen + "], true)"))
                .hasMessageContaining("models_accepted_response_models_bound_chk");
        assertThatThrownBy(() -> jdbc.update("insert into provider_dispatches (dispatch_id, request_id, sequence_no, rung_no,"
                + " try_no, provider, model, streaming, dispatched_at, outcome, usage_provenance, reported_model) values"
                + " (gen_random_uuid(), gen_random_uuid(), 1, 1, 1, 'openai', 'm', false, now(), 'UNKNOWN', 'UNKNOWN', ?)",
                "x".repeat(98)))
                .hasMessageContaining("provider_dispatches_reported_model_bound_chk");
        List<String> ok = jdbc.queryForList("select unnest(array['a','b']::text[])", String.class);
        assertThat(ok).containsExactly("a", "b");
    }

    private static long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Long.class);
    }
}
