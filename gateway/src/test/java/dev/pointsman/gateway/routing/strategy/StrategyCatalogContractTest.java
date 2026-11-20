package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.jev.JevAssessment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The dashboard's ONE strategy catalog names exactly the backend's canonical strategies.
 *
 * <p>The defect this makes impossible: the dashboard kept three hand-typed strategy lists
 * ({@code routingCopy}, {@code routeRehearse}, {@code routeSim}) and none of them knew {@code jev}
 * or, in one case, {@code lints} - so the Diagnose page told an operator whose group used a real,
 * wired strategy that it was "not a rule Pointsman has". {@code RoutingStrategyVocabularyTest}
 * walks routing.yml against the vocabulary, but YAML is as far as a Java test used to reach. This
 * one reads the TypeScript catalog as text, the way the docs guards read Markdown, so the two
 * vocabularies cannot drift apart without a red build.
 *
 * <p>Likewise the task-hint vocabulary the simulator accepts for {@code X-Task-Type}: it must be
 * the classifier's own task set minus {@code unknown}, which the door refuses as a hint.
 */
class StrategyCatalogContractTest {

    private static final Path CATALOG = repoFile("dashboard/src/pages/control/strategyCatalog.ts");

    private static Path repoFile(String relative) {
        Path fromModule = Path.of(relative);
        return Files.exists(fromModule) ? fromModule : Path.of("..").resolve(relative);
    }

    @Test
    @DisplayName("M-ONE-STRATEGY-CATALOG: the TypeScript catalog's names are exactly RoutingStrategies.canonicalNames()")
    void catalogNamesAreTheCanonicalVocabulary() throws IOException {
        String ts = Files.readString(CATALOG);
        Set<String> names = quoted(ts, "name:\\s*\"([a-z][a-z0-9-]*)\"");
        assertThat(names).as("the catalog lists something").isNotEmpty();
        assertThat(names).containsExactlyInAnyOrderElementsOf(RoutingStrategies.canonicalNames());
        // and aliases stay yaml conveniences: the dashboard shows bean names, never cost/latency/usage
        assertThat(names).doesNotContain("cost", "latency", "usage", "linucb");
    }

    @Test
    @DisplayName("the simulator's X-Task-Type vocabulary is the classifier's task set minus 'unknown'")
    void taskHintVocabularyMatchesTheClassifier() throws IOException {
        String ts = Files.readString(CATALOG);
        // the declaration carries a type annotation (`: readonly string[]`) between the name and the `=`
        Matcher line = Pattern.compile("export const TASK_TYPES[^=]*=\\s*\\[([^\\]]*)\\]").matcher(ts);
        assertThat(line.find()).as("TASK_TYPES is exported from the catalog").isTrue();
        Set<String> tasks = quoted(line.group(1), "\"([a-z]+)\"");
        Set<String> expected = JevAssessment.TASKS.stream().filter(t -> !t.equals("unknown")).collect(Collectors.toSet());
        assertThat(tasks).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    @DisplayName("the catalog's yaml aliases are exactly RoutingStrategies.aliases()")
    void aliasMapMatchesTheBackend() throws IOException {
        String ts = Files.readString(CATALOG);
        Matcher block = Pattern.compile("export const STRATEGY_ALIASES[^=]*=\\s*\\{([^}]*)\\}").matcher(ts);
        assertThat(block.find()).as("STRATEGY_ALIASES is exported from the catalog").isTrue();
        Matcher pair = Pattern.compile("([a-z]+):\\s*\"([a-z-]+)\"").matcher(block.group(1));
        java.util.Map<String, String> aliases = new java.util.LinkedHashMap<>();
        while (pair.find()) aliases.put(pair.group(1), pair.group(2));
        assertThat(aliases).containsExactlyInAnyOrderEntriesOf(RoutingStrategies.aliases());
    }

    private static Set<String> quoted(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        Set<String> out = new LinkedHashSet<>();
        while (m.find()) out.add(m.group(1));
        return out;
    }
}
