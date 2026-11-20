package dev.pointsman.gateway.docs;

import dev.pointsman.gateway.routing.strategy.RoutingStrategies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-DOCS-NAVIGATION: a page nothing links to is a page nobody reads.
 *
 * <p>The instance: {@code docs/how-to/jev-routing.md} shipped without a line in the how-to index
 * and without an entry in the strategy menu, so the only route to it was the generated file tree
 * in CLAUDE.md. And the menu page - the one an operator reads to CHOOSE a {@code strategy:} -
 * described ten rules while the registry resolved eleven, one list further out than
 * {@code RoutingStrategyVocabularyTest} reaches. Both are the two-lists-that-disagree class;
 * both are now walked here, the way the other docs guards read Markdown as text.
 */
class DocsNavigationGuardTest {

    private static Path repoFile(String relative) {
        Path fromModule = Path.of(relative);
        return Files.exists(fromModule) ? fromModule : Path.of("..").resolve(relative);
    }

    @Test
    @DisplayName("every how-to guide is linked from the how-to index")
    void everyHowToIsIndexed() throws IOException {
        Path dir = repoFile("docs/how-to");
        String index = Files.readString(dir.resolve("README.md"));
        List<String> guides;
        try (Stream<Path> files = Files.list(dir)) {
            guides = files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".md") && !n.equals("README.md")).sorted().toList();
        }
        assertThat(guides).isNotEmpty();
        for (String guide : guides) {
            assertThat(index).as("docs/how-to/README.md links " + guide).contains("](" + guide + ")");
        }
    }

    @Test
    @DisplayName("the strategy menu names every canonical strategy (by its bean name or its yaml alias)")
    void theStrategyMenuIsComplete() throws IOException {
        String menu = Files.readString(repoFile("docs/routing-strategies.md"));
        for (String canonical : RoutingStrategies.canonicalNames()) {
            boolean named = RoutingStrategies.known().stream()
                    .filter(k -> canonical.equals(RoutingStrategies.canonical(k)))
                    .anyMatch(k -> menu.contains("`" + k + "`"));
            assertThat(named).as("docs/routing-strategies.md describes '" + canonical + "'").isTrue();
        }
    }

    @Test
    @DisplayName("the Jev guide is reachable from the menu, the landing page and the operating notes")
    void theJevGuideIsReachable() throws IOException {
        for (String page : List.of("docs/routing-strategies.md", "docs/README.md", "docs/operating-notes.md")) {
            assertThat(Files.readString(repoFile(page))).as(page).contains("how-to/jev-routing.md");
        }
    }
}
