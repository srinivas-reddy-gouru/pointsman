package dev.pointsman.gateway.quality;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * STEP 3, B4: quality evidence retention over real PostgreSQL (Flyway). Off by default deletes nothing; on, eligible
 * rows go in bounded batches and protected rows - audit-selected decisions' events, unresolved auxiliary attempts -
 * stay; the size gauge reports either way.
 */
@Testcontainers(disabledWithoutDocker = true)
class QualityRetentionTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static JdbcTemplate jdbc;
    private static final Instant NOW = Instant.parse("2026-10-08T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @BeforeAll
    static void migrate() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
    }

    @BeforeEach
    void clean() {
        for (String t : new String[] {"quality_events", "quality_audit_jobs", "quality_aux_attempts", "quality_audit_drops"}) {
            jdbc.update("delete from " + t);
        }
    }

    private static Timestamp ago(int days) {
        return Timestamp.from(NOW.minus(Duration.ofDays(days)));
    }

    private void event(UUID org, String decision, int ageDays) {
        jdbc.update("insert into quality_events (org_id, source, source_identity, external_id, revision, decision_id,"
                + " served_model, serving_key, evidence_key, rubric_id, rubric_version, outcome, status, lane, payload_hash,"
                + " observed_at, ingested_at) values (?, 'VOLUNTARY', 'v', ?, 0, ?, 'm', 's', 'e', 'r', '1', 'SUCCESS',"
                + " 'OBSERVED', 'VOLUNTARY', 'h', ?, ?)", org, UUID.randomUUID().toString(), decision, ago(ageDays), ago(ageDays));
    }

    private void auditJob(UUID org, String decision) {
        jdbc.update("insert into quality_audit_jobs (id, org_id, decision_id, profile_id, served_model,"
                + " inclusion_probability, status, selected_at, updated_at) values (?, ?, ?, 'p', 'm', 0.5, 'COMPLETED', ?, ?)",
                UUID.randomUUID(), org, decision, ago(400), ago(400));
    }

    private void attempt(String state, Integer settledDaysAgo) {
        jdbc.update("insert into quality_aux_attempts (id, account_id, kind, correlation, state, reserved_micros,"
                + " actual_micros, created_at, deadline_at, settled_at) values (?, 'a', 'JUDGE', 'c', ?, 10, ?, ?, ?, ?)",
                UUID.randomUUID(), state, "SETTLED".equals(state) ? 5L : null, ago(800), ago(800),
                settledDaysAgo == null ? null : ago(settledDaysAgo));
    }

    private void drop(int ageDays) {
        jdbc.update("insert into quality_audit_drops (profile_id, hour_start, dropped) values (?, ?, 1)",
                UUID.randomUUID().toString(), ago(ageDays));
    }

    private static long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Long.class);
    }

    private QualityRetention retention(boolean enabled, int batch, int maxBatches, SimpleMeterRegistry meters) {
        return new QualityRetention(jdbc, meters, enabled, 365, 730, 90, batch, maxBatches, CLOCK);
    }

    private void fixture() {
        UUID org = UUID.randomUUID();
        for (int i = 0; i < 5; i++) event(org, "old-" + i, 400);   // eligible
        event(org, "audited", 400);                                // protected: an audit job selected its decision
        auditJob(org, "audited");
        event(UUID.randomUUID(), "audited", 400);                  // same decision id, other org: not protected
        event(org, "young", 10);                                   // within lifetime
        attempt("SETTLED", 800);                                   // eligible
        attempt("RELEASED", 800);                                  // eligible
        attempt("UNKNOWN", null);                                  // unresolved: protected
        attempt("RESERVED", null);                                 // unresolved: protected
        attempt("SETTLED", 10);                                    // within lifetime
        drop(100);                                                 // eligible
        drop(10);
    }

    @Test
    @DisplayName("Disabled (the default): nothing is deleted, and the gauge still reports each table")
    void disabledDeletesNothing() {
        fixture();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        QualityRetention r = retention(false, 1000, 100, meters);
        assertThat(r.purge()).isEmpty();
        assertThat(count("quality_events")).isEqualTo(8);
        assertThat(count("quality_aux_attempts")).isEqualTo(5);
        assertThat(count("quality_audit_drops")).isEqualTo(2);
        r.measure();
        assertThat(meters.get("pointsman.quality.retention.rows").tag("table", "quality_events").gauge().value()).isEqualTo(8);
    }

    @Test
    @DisplayName("Enabled: eligible rows go; audit-selected events and unresolved attempts stay")
    void enabledProtectsReferencedAndUnresolvedRows() {
        fixture();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        var deleted = retention(true, 1000, 100, meters).purge();
        assertThat(deleted).containsEntry("quality_events", 6L).containsEntry("quality_aux_attempts", 2L)
                .containsEntry("quality_audit_drops", 1L);
        assertThat(jdbc.queryForList("select decision_id from quality_events order by decision_id", String.class))
                .containsExactly("audited", "young");
        assertThat(jdbc.queryForList("select state from quality_aux_attempts order by state", String.class))
                .containsExactly("RESERVED", "SETTLED", "UNKNOWN");
        assertThat(meters.get("pointsman.quality.retention.rows").tag("table", "quality_aux_attempts").gauge().value())
                .isEqualTo(3);
        assertThat(meters.counter("pointsman.quality.retention.deleted", "table", "quality_events").count()).isEqualTo(6);
    }

    @Test
    @DisplayName("Bounded: one run deletes at most max-batches x batch-size per table; the next run continues")
    void aRunIsBounded() {
        UUID org = UUID.randomUUID();
        for (int i = 0; i < 25; i++) event(org, "old-" + i, 400);
        QualityRetention r = retention(true, 4, 3, new SimpleMeterRegistry());
        assertThat(r.purge()).containsEntry("quality_events", 12L);
        assertThat(count("quality_events")).isEqualTo(13);
        assertThat(r.purge()).containsEntry("quality_events", 12L);
        assertThat(r.purge()).containsEntry("quality_events", 1L);
        assertThat(count("quality_events")).isZero();
    }

    @Test
    void enabledRefusesNonPositiveSettings() {
        assertThatThrownBy(() -> new QualityRetention(jdbc, new SimpleMeterRegistry(), true, 0, 730, 90, 1000, 100, CLOCK))
                .isInstanceOf(IllegalStateException.class);
    }
}
