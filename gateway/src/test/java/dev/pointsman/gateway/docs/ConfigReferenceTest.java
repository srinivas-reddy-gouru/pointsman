package dev.pointsman.gateway.docs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-CONFIG-REFERENCE-GENERATED: the published configuration page IS the shipped
 * {@code .env.example}, rendered - never a second list of the same settings maintained by hand.
 *
 * <p>Without this the page is a snapshot that looks authoritative and rots quietly, which is the
 * failure this project keeps finding one layer at a time: a document asserting a property nothing
 * checks. Here the property is checkable, so it is checked.
 */
class ConfigReferenceTest {

    private static final Path ENV = Path.of("..", "docker", ".env.example");
    private static final Path LEARNER_ENV = Path.of("..", "docker", "learner.env.example");
    private static final Path PAGE = Path.of("..", "docs", "reference", "configuration.md");

    @Test
    @DisplayName("M-CONFIG-REFERENCE-GENERATED: the page matches what .env.example generates")
    void thePageMatchesTheFileItIsGeneratedFrom() throws Exception {
        String generated = ConfigReferenceGenerator.generate(ENV, LEARNER_ENV);

        if (Boolean.getBoolean("pointsman.docs.write")) {
            Files.createDirectories(PAGE.getParent());
            Files.writeString(PAGE, generated, StandardCharsets.UTF_8);
            return;
        }

        assertThat(PAGE).as("the generated reference must be committed, not built on demand")
                .exists();
        assertThat(Files.readString(PAGE, StandardCharsets.UTF_8))
                .as("docs/reference/configuration.md is stale. It is GENERATED from "
                        + "docker/.env.example and docker/learner.env.example - do not edit it by hand. Regenerate with: "
                        + "./mvnw test -Dtest=ConfigReferenceTest -Dpointsman.docs.write=true")
                .isEqualTo(generated);
    }

    @Test
    @DisplayName("the Jev data-export disclosure survives generation (a banner shape once swallowed it)")
    void jevDisclosureSurvivesGeneration() throws Exception {
        // The first shipped block put six lines of prose BETWEEN two banners; the generator treats a
        // banner as a section boundary and cleared them, so eighteen settings - one of which exports
        // customer prompt text to a third party - reached the page with no explanation at all.
        String generated = ConfigReferenceGenerator.generate(ENV, LEARNER_ENV);
        int heading = generated.indexOf("## Optional Jev task routing");
        assertThat(heading).as("the Jev block renders as a titled section").isPositive();
        String section = generated.substring(heading, generated.indexOf("POINTSMAN_JEV_ENABLED", heading));
        assertThat(section).contains("exports accepted conversation text").contains("operator-paid");
    }

    @Test
    @DisplayName("the generator actually finds settings - an empty page would pass the comparison")
    void theGeneratorFindsTheSettings() throws Exception {
        String generated = ConfigReferenceGenerator.generate(ENV);

        // Absence read as success, guarded: a parser that silently matched nothing would produce a
        // header and no entries, and the comparison above would happily agree with a committed
        // copy of the same emptiness.
        long entries = generated.lines().filter(l -> l.startsWith("- `")).count();
        assertThat(entries).as("the parser should find roughly the file's whole key list")
                .isGreaterThan(100);
        assertThat(generated).contains("POINTSMAN_AUTH_PEPPER", "no default; you supply this");

        // The indented examples inside prose are NOT settings: counting one of those as
        // real put OPENAI_API_KEY in the page twice, the second time with a default it
        // does not have.
        assertThat(generated.lines().filter(l -> l.startsWith("- `OPENAI_API_KEY`")).count())
                .as("each setting appears exactly once").isEqualTo(1);
    }

    @Test
    @DisplayName("the learner's file renders on the same page, and carries none of the gateway's secrets")
    void theLearnerSectionIsRenderedAndSeparate() throws Exception {
        String page = ConfigReferenceGenerator.generate(ENV, LEARNER_ENV);
        int learnerAt = page.indexOf("# The learner (policy-service)");
        assertThat(learnerAt).isPositive();
        String learner = page.substring(learnerAt);
        assertThat(learner).contains("- `BANDIT_DECAY_GAMMA`", "- `BANDIT_SEED_STRENGTH`", "- `LINUCB_ALPHA`");
        assertThat(learner).doesNotContain("OPENAI_API_KEY", "POINTSMAN_AUTH_PEPPER", "POINTSMAN_ADMIN_PASSWORD");
        // and the gateway's file no longer carries the learner's keys at all
        assertThat(ConfigReferenceGenerator.generate(ENV)).doesNotContain("- `BANDIT_DECAY_GAMMA`");
    }

    @Test
    @DisplayName("the generated document has one final newline, not a whitespace-only final line")
    void generatedPageEndsWithOneNewline() throws Exception {
        String page = ConfigReferenceGenerator.generate(ENV, LEARNER_ENV);
        assertThat(page).endsWith("- `BANDIT_PENDING_SWEEP_INTERVAL_SECS` - defaults to `60.0`.\n")
                .doesNotEndWith("\n\n");
    }
}
