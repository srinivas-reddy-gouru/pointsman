package dev.pointsman.gateway.tenancy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The audit listing's DEFAULT SHAPE, against real Postgres - the shape everyone calls first
 * and the one that had never worked: {@code (:since is null or e.occurredAt >= :since)} was
 * the exact null-Instant bind Postgres cannot type ("could not determine data type of
 * parameter" - reproduced red by this class before the fix), the same gotcha the observe
 * queries hit and fixed with sentinel bounds while the audit door never got the treatment.
 * The contract is now sentinel-bounded ({@code NO_LOWER_BOUND} = EPOCH, substituted at the
 * door): a null since no longer reaches the query at all. H2 types the null happily, which is
 * why a green estate never saw it and why THIS test must run on the container database or it
 * proves nothing.
 *
 * <p>Fixture note, per the coincidence rule (three fixtures in this program have agreed with
 * the bug they were meant to catch): the two rows differ in every field the query touches -
 * different targets, different instants - so a filter that silently matched everything or
 * nothing would show.
 */
// SCHEMA: entity-generated on Postgres (create-drop), NOT the migrations. This class proves the
// DIALECT - the null-Instant bind Postgres could not type and H2 typed happily - and none of the migrations' constraints; FlywayValidateBootTest carries
// those. SchemaProvenanceDeclaredTest requires this line on every create-drop Postgres class so
// "Postgres-backed" cannot be read as "constraints proven" (the 2026-09-04 misreading).
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class AdminAuditQueryPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",
                () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.flyway.enabled", () -> "false");
    }

    @Autowired
    AdminAuditEventRepository audits;
    @Autowired
    javax.sql.DataSource dataSource;

    private void seedTwo() {
        audits.save(new AdminAuditEvent("op-a", "key.issue", "API_KEY", "key-111", java.util.Map.of()));
        audits.save(new AdminAuditEvent("op-b", "org.create", "ORG", "org-222", java.util.Map.of()));
        audits.flush();
        // The entity stamps occurredAt itself and exposes no setter (the trail is append-only
        // by design), so the older row is aged the way the database would see it.
        new org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
                "update admin_audit_events set occurred_at = ? where target_id = 'org-222'",
                java.sql.Timestamp.from(Instant.now().minus(10, ChronoUnit.DAYS)));
    }

    @Test
    void theBareListingWorksOnPostgres() {
        seedTwo();
        var page = audits.search(null, AdminAuditEventRepository.NO_LOWER_BOUND, PageRequest.of(0, 50));
        assertThat(page.getContent()).hasSize(2);
        assertThat(page.getContent().get(0).getTargetId())
                .as("newest first").isEqualTo("key-111");
    }

    @Test
    void targetOnlyWorksOnPostgres() {
        seedTwo();
        assertThat(audits.search("org-222", AdminAuditEventRepository.NO_LOWER_BOUND, PageRequest.of(0, 50)).getContent())
                .hasSize(1);
    }

    @Test
    void sinceStillNarrowsWhenSupplied() {
        seedTwo();
        assertThat(audits.search(null, Instant.now().minus(1, ChronoUnit.DAYS),
                PageRequest.of(0, 50)).getContent())
                .as("the 10-day-old row falls outside a 1-day window").hasSize(1);
    }
}
