package dev.pointsman.gateway.docs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * M-SCHEMA-PROVENANCE-DECLARED: a test that boots a Postgres container says which schema it runs.
 *
 * <p>The schema-provenance audit (2026-09-04) read "Postgres-backed" as "runs the migrations'
 * constraints" and concluded the exposure was three constraints, when ten of the twenty-nine
 * container classes ran Hibernate create-drop off the entities and had never met a migration.
 * Two of those were genuine migration tests driving Flyway by hand, six wrote through doors and
 * have since been converted, and two prove the dialect and nothing else. The misreading was the
 * defect: the tests were right, the impression they gave was not.
 *
 * <p>So every class that starts a Postgres container must be one of three things, and say so in
 * a form this test can read: it enables Flyway, it drives Flyway itself, or it carries the
 * marker line naming itself entity-generated with the reason. A create-drop Postgres class with
 * no marker fails the build; a marked class that also enables Flyway fails too, since the marker
 * would then be the lie. The marked set is pinned exactly, so the next dialect-only class is a
 * deliberate addition with a reason rather than a quiet one. No context: this reads sources.
 */
class SchemaProvenanceDeclaredTest {

    static final Path TESTS = Path.of("src", "test", "java");
    static final String MARKER = "SCHEMA: entity-generated on Postgres";
    static final List<String> MARKED_BY_RULING = List.of(
            // row-lock serialization (SELECT ... FOR UPDATE) of the last-global-administrator rule through the real
            // repository and service: a dialect behaviour, not a migration constraint (b0c3fdf1)
            "AdminAccountSafetyPostgresTest",
            "AdminAuditQueryPostgresTest", "ApiKeyPostgresPersistenceTest");

    @Test
    @DisplayName("every Postgres container class runs the migrations, drives them, or declares that it does not")
    void everyContainerClassDeclaresItsSchema() throws IOException {
        TreeSet<String> undeclared = new TreeSet<>();
        TreeSet<String> lying = new TreeSet<>();
        TreeSet<String> marked = new TreeSet<>();
        int containers = 0;
        try (Stream<Path> files = Files.walk(TESTS)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String s = Files.readString(p, StandardCharsets.UTF_8);
                if (!s.contains("PostgreSQLContainer")) continue;
                if (p.getFileName().toString().equals("SchemaProvenanceDeclaredTest.java")) continue; // this file names every form
                containers++;
                String name = p.getFileName().toString().replace(".java", "");
                // whitespace-insensitive (integration, 17 Oct 2026): a compactly written ()->"true" enables Flyway too
                String compact = s.replaceAll("\\s+", "");
                boolean flywayOn = compact.contains("\"spring.flyway.enabled\",()->\"true\"")
                        || compact.contains("spring.flyway.enabled=true");
                boolean drivesFlyway = s.contains("Flyway.configure(");
                boolean hasMarker = s.contains(MARKER);
                if (hasMarker) marked.add(name);
                if (hasMarker && (flywayOn || drivesFlyway)) lying.add(name);
                if (!hasMarker && !flywayOn && !drivesFlyway) undeclared.add(name);
            }
        }
        assertThat(containers).as("the walk found the container classes").isGreaterThan(20);
        assertThat(undeclared)
                .as("Postgres container classes on an entity-generated schema with no marker: say so or enable Flyway")
                .isEmpty();
        assertThat(lying).as("a marked class that also runs the migrations: the marker is the lie").isEmpty();
        assertThat(marked).as("the entity-generated set is pinned; a new one is a ruling with a reason")
                .containsExactlyElementsOf(MARKED_BY_RULING);
    }
}
