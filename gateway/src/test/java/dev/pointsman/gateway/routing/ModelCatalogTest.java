package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.registry.TestRegistries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link ModelCatalog} — the known-model substrate built from groups, pricing, aliases, catalog. */
class ModelCatalogTest {

    private final ModelCatalog catalog = TestRegistries.catalog(
            new RoutingProperties(List.of(), "openai", Map.of(
                    "chat-smart", new RoutingProperties.ModelGroup("priority", List.of(
                            new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                            new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1))))),
            new PricingProperties(Map.of(
                    "gpt-4o", new PricingProperties.ModelRate(new BigDecimal("0.0025"), new BigDecimal("0.01")),
                    "gpt-4o-mini", new PricingProperties.ModelRate(new BigDecimal("0.00015"), new BigDecimal("0.0006")))),
            new ModelAliasProperties(Map.of(
                    "claude-3-haiku-20240307", "claude-haiku-4-5",
                    "gpt-4", "gpt-4o")),
            new CatalogProperties(Map.of(
                    "gpt-4o-mini", new CatalogProperties.ModelMetadata(
                            "openai", "gpt-4o", "economy", new BigDecimal("0.0004"),
                            List.of("text", "image"), 128000, List.of("tools", "json"), List.of("fast")),
                    "llama3.3", new CatalogProperties.ModelMetadata(
                            "ollama", "llama", "economy", null,
                            List.of("text"), 128000, List.of("tools"), List.of()))));

    @Test
    void recognisesGroupNamesCandidatesPricedModelsAliasesAndCatalogue() {
        assertThat(catalog.isKnown("chat-smart")).isTrue();                 // group name
        assertThat(catalog.isKnown("gpt-4o-mini")).isTrue();               // candidate + priced + catalogued
        assertThat(catalog.isKnown("claude-haiku-4-5")).isTrue();          // candidate + alias target
        assertThat(catalog.isKnown("gpt-4o")).isTrue();                    // priced + alias target
        assertThat(catalog.isKnown("gpt-4")).isTrue();                     // alias key (deprecated id)
        assertThat(catalog.isKnown("llama3.3")).isTrue();                  // catalogue-only model
        assertThat(catalog.isKnown("nope-9000")).isFalse();
        assertThat(catalog.isKnown(null)).isFalse();
    }

    @Test
    void exposesMetadataForCataloguedModels() {
        CatalogProperties.ModelMetadata gpt = catalog.metadata("gpt-4o-mini").orElseThrow();
        assertThat(gpt.tier()).isEqualTo("economy");
        assertThat(gpt.supportsModality("image")).isTrue();
        assertThat(gpt.supportsParam("tools")).isTrue();
        assertThat(gpt.costPer1k()).isEqualByComparingTo("0.0004");

        CatalogProperties.ModelMetadata llama = catalog.metadata("llama3.3").orElseThrow();
        assertThat(llama.hasModality()).isTrue();
        assertThat(llama.supportsModality("image")).isFalse();   // text-only — the vision-filter case

        assertThat(catalog.metadata("claude-haiku-4-5")).isEmpty();   // known but not catalogued → no metadata
        assertThat(catalog.metadata("unknown")).isEmpty();
    }

    @Test
    void longestKnownPrefixResolvesVersionedNames() {
        assertThat(catalog.longestKnownPrefix("claude-haiku-4-5-6")).hasValue("claude-haiku-4-5");
        // version suffix (separator + digit), longest known prefix wins
        assertThat(catalog.longestKnownPrefix("gpt-4o-mini-2024-07-18")).hasValue("gpt-4o-mini");
    }

    @Test
    void doesNotPrefixMatchADifferentFamilyMember() {
        // -mini / -turbo are different models, not versions of gpt-4o → never resolve to gpt-4o
        assertThat(catalog.longestKnownPrefix("gpt-4o-turbo")).isEmpty();
        assertThat(catalog.longestKnownPrefix("gpt-4o-minii")).isEmpty();   // typo → fuzzy's job, not this
    }

    @Test
    void exactNamesAndUnknownsAreNotPrefixMatches() {
        assertThat(catalog.longestKnownPrefix("gpt-4o")).isEmpty();        // exact, not a strict extension
        assertThat(catalog.longestKnownPrefix("totally-unknown")).isEmpty();
        assertThat(catalog.longestKnownPrefix(null)).isEmpty();
    }

    // ── Common-prefix matching ───────────────────────────────────────────────────────────────────

    @Test
    void longestCommonPrefixMatchFindsNearFamilyInputs() {
        // gpt-4-mini-* shares 'gpt-4' (5 chars) with gpt-4o-mini; min=5 fires
        assertThat(catalog.longestCommonPrefixMatch("gpt-4-mini-2024-07-18", 5)).hasValue("gpt-4o-mini");
        // gpt-4o-turbo shares 'gpt-4o-' (7 chars) with gpt-4o-mini; min=5 fires
        assertThat(catalog.longestCommonPrefixMatch("gpt-4o-turbo", 5)).hasValue("gpt-4o-mini");
    }

    @Test
    void longestCommonPrefixMatchPrefersLongerModelOnTie() {
        // Both gpt-4o-mini (11 chars) and gpt-4o (6 chars) share 'gpt-4' (5 chars) with this input.
        // gpt-4o-mini is iterated first (longest-first) → wins.
        assertThat(catalog.longestCommonPrefixMatch("gpt-4-something", 5)).hasValue("gpt-4o-mini");
    }

    @Test
    void longestCommonPrefixMatchReturnsEmptyWhenNothingSharesSufficientPrefix() {
        // 'abc-model' shares nothing at ≥5 chars with any known model
        assertThat(catalog.longestCommonPrefixMatch("abc-model", 5)).isEmpty();
        // 'gpt-xyz' shares only 'gpt-' (4 chars) with all gpt-* models; min=5 blocks it
        assertThat(catalog.longestCommonPrefixMatch("gpt-xyz-model", 5)).isEmpty();
    }

    @Test
    void longestCommonPrefixMatchFiresWhenSharedPrefixEqualsMin() {
        // 'gpt-4' (5 chars) shares exactly 5 chars ('gpt-4') with gpt-4o-mini; min=5 → fires
        assertThat(catalog.longestCommonPrefixMatch("gpt-4", 5)).hasValue("gpt-4o-mini");
        // 'gpt-4-something' (15 chars) shares 'gpt-4' (5 chars) with gpt-4o-mini; min=5 → fires
        assertThat(catalog.longestCommonPrefixMatch("gpt-4-something", 5)).hasValue("gpt-4o-mini");
    }

    @Test
    void longestCommonPrefixMatchRejectsInputsShorterThanMin() {
        // Input must be ≥ minSharedLength to pass the guard
        assertThat(catalog.longestCommonPrefixMatch("gpt", 5)).isEmpty();   // 3 chars < 5
        assertThat(catalog.longestCommonPrefixMatch("gp", 5)).isEmpty();
        assertThat(catalog.longestCommonPrefixMatch(null, 5)).isEmpty();
    }

    @Test
    void longestCommonPrefixMatchNeverReturnsGroupNames() {
        // 'chat-smart' is a group — not in knownModelsByLengthDesc.
        // 'chat-smart-xl' would share 'chat-smart' (10 chars) if groups were candidates.
        assertThat(catalog.longestCommonPrefixMatch("chat-smart-xl-model", 5))
                .satisfies(opt -> opt.ifPresent(m -> assertThat(m).isNotEqualTo("chat-smart")));
    }

    @ParameterizedTest
    @CsvSource({
            "gpt-4o-mini,   gpt-4o-mini,   11",  // identical → full length
            "gpt-4o-mini-x, gpt-4o-mini,   11",  // input longer
            "gpt-4-mini,    gpt-4o-mini,    5",  // diverge at position 5 ('-' vs 'o')
            "gpt-4o-turbo,  gpt-4o-mini,    7",  // diverge at position 7 ('t' vs 'm')
            "abc,           gpt-4o-mini,    0",  // no match
    })
    void commonPrefixLengthIsCorrect(String a, String b, int expected) {
        assertThat(ModelCatalog.commonPrefixLength(a, b)).isEqualTo(expected);
    }

    // ── Fuzzy matching ───────────────────────────────────────────────────────────────────────────

    @Test
    void fuzzyMatchFindsClosestKnownModelWithinDistance() {
        assertThat(catalog.fuzzyMatch("gpt-4o-minii", 2)).hasValue("gpt-4o-mini");   // 1 insert
        assertThat(catalog.fuzzyMatch("gpt-4o-mni", 2)).hasValue("gpt-4o-mini");     // 1 delete
        assertThat(catalog.fuzzyMatch("claude-haiku-4.5", 2)).hasValue("claude-haiku-4-5"); // 1 sub
    }

    @Test
    void fuzzyMatchReturnsEmptyWhenNothingIsWithinDistance() {
        assertThat(catalog.fuzzyMatch("totally-unrelated-model", 2)).isEmpty();
        assertThat(catalog.fuzzyMatch("GPT-4O-MINI", 2)).isEmpty();  // case mismatch, 8 subs >> 2
        assertThat(catalog.fuzzyMatch("gpt-4o-miniiii", 2)).isEmpty(); // length gap 3 > 2
    }

    @Test
    void fuzzyMatchRejectsInputsBelowMinimumLength() {
        assertThat(catalog.fuzzyMatch("gpt", 2)).isEmpty();    // 3 chars < 6
        assertThat(catalog.fuzzyMatch("abc", 2)).isEmpty();    // 3 chars < 6
        assertThat(catalog.fuzzyMatch("gpt-4", 2)).isEmpty();  // 5 chars < 6
        assertThat(catalog.fuzzyMatch(null, 2)).isEmpty();
    }

    @Test
    void fuzzyMatchNeverReturnsGroupNames() {
        // "chat-smart" is a group name — not in the concrete-model set, so never returned.
        // "chat-sart" (distance 1) would match chat-smart if groups were candidates.
        assertThat(catalog.fuzzyMatch("chat-sart", 2))
                .satisfies(opt -> opt.ifPresent(m -> assertThat(m).isNotEqualTo("chat-smart")));
    }

    @Test
    void fuzzyMatchPrefersLongerModelOnTie() {
        // "gpt-4o-mini" (11 chars) and "gpt-4o" (6 chars) both start with "gpt-4o".
        // "gpt-4o-mnii" (11 chars) is distance 1 from "gpt-4o-mini" (11 chars)
        // and much farther from "gpt-4o" (6 chars, length diff 5 > 2 → skipped early).
        assertThat(catalog.fuzzyMatch("gpt-4o-mnii", 2)).hasValue("gpt-4o-mini");
    }

    // ── Levenshtein ──────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({
            "abc,           abc,            0",  // identical
            "abc,           ab,             1",  // 1 delete
            "ab,            abc,            1",  // 1 insert
            "abc,           axc,            1",  // 1 substitution
            "gpt-4o-mini,   gpt-4o-minii,   1",  // 1 insert at end
            "gpt-4o-minii,  gpt-4o-mini,    1",  // 1 delete at end
            "claude-h-4-5,  claude-haiku-4-5,4", // 4 inserts (a,i,k,u inserted after 'h')
            "kitten,        sitting,         3",  // classic Levenshtein example
            "saturday,      sunday,          3",  // classic Levenshtein example
    })
    void levenshteinDistanceIsCorrect(String a, String b, int expected) {
        assertThat(ModelCatalog.levenshtein(a, b, 10)).isEqualTo(expected);
    }

    @Test
    void levenshteinSymmetric() {
        assertThat(ModelCatalog.levenshtein("gpt-4o-mini", "gpt-4o-minii", 5))
                .isEqualTo(ModelCatalog.levenshtein("gpt-4o-minii", "gpt-4o-mini", 5));
    }

    @Test
    void levenshteinEarlyExitWhenLengthGapExceedsThreshold() {
        // length diff = 5 > 2 → early exit, returns maxDistance+1 without full row computation
        int result = ModelCatalog.levenshtein("abc", "abcdefgh", 2);
        assertThat(result).isGreaterThan(2);
    }

    @Test
    void levenshteinEarlyExitMidRowWhenRunningMinExceedsThreshold() {
        // completely different strings: min of row will exceed 2 early
        int result = ModelCatalog.levenshtein("aaaaa", "zzzzz", 2);
        assertThat(result).isGreaterThan(2);
    }
}
